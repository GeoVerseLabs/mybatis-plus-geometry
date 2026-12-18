package io.github.geoverselabs.mybatis.geometry.spatial;

import io.github.geoverselabs.mybatis.geometry.exception.UnsupportedSpatialFunctionException;
import io.github.geoverselabs.mybatis.geometry.strategy.DatabaseType;
import io.github.geoverselabs.mybatis.geometry.strategy.GeometryHandlerStrategy;
import io.github.geoverselabs.mybatis.geometry.strategy.GeometryStrategyFactory;
import org.locationtech.jts.geom.Geometry;

import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialFunction.*;

/**
 * Maps the database-neutral {@link SpatialFunction}s to the SQL of one database.
 *
 * <p>A dialect is an immutable set of SQL templates, one per supported function, plus the way a JTS
 * geometry is bound as a parameter. The built-in dialects normalise the differences between the
 * databases (verified against MySQL 8.0, MariaDB 10.5/11.4 and PostGIS 3.0/3.4):</p>
 * <ul>
 *   <li><strong>Axis order</strong>: MySQL 8 reads and writes WKT/WKB of geographic SRIDs (4326) in
 *       latitude-longitude order and its {@code ST_X} returns the latitude. The MySQL dialect passes
 *       {@code 'axis-order=long-lat'} and reads ordinates after relabelling to SRID 0, so x is the
 *       longitude everywhere.</li>
 *   <li><strong>Units</strong>: {@code *_SPHERE} functions use a sphere of
 *       {@value #EARTH_MEAN_RADIUS} m on every database (the defaults differ: MariaDB and MySQL for
 *       SRID 0 use 6370986 m), {@code *_SPHEROID} functions use the WGS 84 ellipsoid (MySQL geographic
 *       SRS, PostGIS {@code geography}). Plain functions keep each database's native semantics.</li>
 *   <li><strong>Predicates</strong> follow the OGC/DE-9IM definitions (as JTS): the MySQL dialect turns
 *       the NULLs MySQL returns for some geometry types into false, the MariaDB dialect replaces its
 *       incorrect {@code ST_Contains}, {@code ST_Within}, {@code ST_Crosses} and {@code ST_Overlaps}
 *       by {@code ST_Relate}. Rewritten predicates keep an {@code MBRIntersects} conjunct so that a
 *       spatial index is still used. Edges stay native: straight lines in the plane on PostGIS
 *       {@code geometry} and MariaDB, geodesics for MySQL geographic SRIDs.</li>
 *   <li><strong>Missing functions</strong> are emulated when an exact equivalent exists (MariaDB
 *       {@code COVERS} through {@code ST_Relate}, MySQL {@code CENTROID}/{@code ENVELOPE}/... on
 *       geographic SRIDs through SRID 0) and otherwise reported by
 *       {@link UnsupportedSpatialFunctionException} when the SQL is built.</li>
 *   <li><strong>Parameters</strong>: geometries are bound in the database's storage format (MySQL
 *       internal format bytes, PostGIS hex EWKB with {@code CAST(? AS geometry)}), with their SRID.</li>
 * </ul>
 *
 * <p>Custom dialects, for example for a PostGIS-compatible database, are derived with
 * {@link #toBuilder()} or created with {@link #builder(String)}. Templates reference the function
 * arguments as {@code {0}}, {@code {1}}, ...</p>
 *
 * <p>The dialect used when none is given ({@link #getDefault()}) is configured by Spring Boot
 * ({@code mybatis.geometry.spatial-dialect}, or detected from the DataSource) or with
 * {@link #setDefault(SpatialDialect)}.</p>
 */
public final class SpatialDialect {

    /**
     * Sphere radius used by the {@code *_SPHERE} functions: the mean radius of the WGS 84 ellipsoid,
     * {@code (2a + b) / 3}, in metres. PostGIS and MySQL (for geographic SRIDs) use it by default.
     */
    public static final double EARTH_MEAN_RADIUS = 6371008.7714;

    private static final String RADIUS = "6371008.7714";

    /** MySQL/MariaDB bounding-box test that the optimizer can answer from a spatial index. */
    private static final String MBR = "MBRIntersects({0}, {1})";

    /** 0, or NULL when an argument is NULL (as the predicate it stands in for). */
    private static final String FALSE_UNLESS_NULL = "IF({0} IS NULL OR {1} IS NULL, NULL, 0)";

    private static final String NO_ELLIPSOID = "%s calculates in Cartesian coordinates only; use the _SPHERE variant "
        + "(within 0.5%% of the ellipsoid) or compute in Java";

    /** MySQL 8.0+ (geographic SRS aware). */
    public static final SpatialDialect MYSQL = mysql();

    /** MariaDB 10.5+ (Cartesian calculations only). */
    public static final SpatialDialect MARIADB = mariadb();

    /** PostgreSQL with PostGIS 3.0+. */
    public static final SpatialDialect POSTGIS = postgis();

    private static volatile SpatialDialect defaultDialect;

    private final String name;
    private final DatabaseType databaseType;
    private final GeometryHandlerStrategy strategy;
    private final SqlTemplate parameterTemplate;
    private final Map<SpatialFunction, SqlTemplate> templates;
    private final Map<SpatialFunction, String> hints;
    private final boolean relateDimensions;

    private SpatialDialect(Builder builder) {
        this.name = builder.name;
        this.relateDimensions = builder.relateDimensions;
        this.databaseType = builder.databaseType;
        this.strategy = builder.strategy;
        this.parameterTemplate = builder.parameterTemplate;
        this.templates = Collections.unmodifiableMap(new EnumMap<>(builder.templates));
        Map<SpatialFunction, String> h = new EnumMap<>(SpatialFunction.class);
        h.putAll(builder.hints);
        h.keySet().removeAll(templates.keySet());
        this.hints = Collections.unmodifiableMap(h);
    }

    // ==================== Default and detection ====================

    /**
     * The dialect used when none is given: the one set with {@link #setDefault(SpatialDialect)}, or
     * otherwise the one matching the default geometry strategy
     * ({@link GeometryStrategyFactory#getDefaultStrategy()}): PostGIS for PostgreSQL, MySQL otherwise.
     *
     * @return the default dialect, never null
     */
    public static SpatialDialect getDefault() {
        SpatialDialect d = defaultDialect;
        if (d != null) {
            return d;
        }
        return forDatabaseType(GeometryStrategyFactory.getDefaultStrategy().getSupportedDatabaseType());
    }

    /**
     * Set the dialect used when none is given. Spring Boot auto-configuration calls this with the
     * {@code SpatialDialect} bean.
     *
     * @param dialect the dialect; null restores the derivation from the default geometry strategy
     */
    public static void setDefault(SpatialDialect dialect) {
        defaultDialect = dialect;
    }

    /**
     * The built-in dialect for a storage type: {@link #POSTGIS} for PostgreSQL, {@link #MYSQL} otherwise.
     * MariaDB cannot be told apart from MySQL by {@link DatabaseType}; use {@link #detect(DatabaseMetaData)}.
     *
     * @param type the database type, may be null
     * @return the dialect
     */
    public static SpatialDialect forDatabaseType(DatabaseType type) {
        return type == DatabaseType.POSTGRESQL ? POSTGIS : MYSQL;
    }

    /**
     * Detect the dialect of a connection. MariaDB is recognised by its product name (MariaDB
     * Connector/J) or by its version string ({@code 10.11.6-MariaDB}, also reported through MySQL
     * Connector/J); then the product name ({@code MySQL}, {@code PostgreSQL}) and finally the JDBC URL
     * scheme are used.
     *
     * @param metaData the connection metadata
     * @return the dialect, or null when the database is not recognised
     * @throws SQLException if the driver fails
     */
    public static SpatialDialect detect(DatabaseMetaData metaData) throws SQLException {
        String product = lower(metaData.getDatabaseProductName());
        String version = lower(metaData.getDatabaseProductVersion());
        if (product.contains("mariadb") || version.contains("mariadb")) {
            return MARIADB;
        }
        if (product.startsWith("mysql")) {
            return MYSQL;
        }
        if (product.startsWith("postgresql") || product.equals("postgres")) {
            return POSTGIS;
        }
        return fromJdbcUrl(metaData.getURL());
    }

    /**
     * Built-in dialect for the scheme of a JDBC URL ({@code jdbc:[wrapper:]mariadb|mysql|postgresql:}).
     */
    static SpatialDialect fromJdbcUrl(String jdbcUrl) {
        String url = lower(jdbcUrl).trim();
        if (!url.startsWith("jdbc:")) {
            return null;
        }
        int end = url.length();
        for (int i = 5; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == ';' || c == '@') {
                end = i;
                break;
            }
        }
        String[] segments = url.substring(5, end).split(":", 3);
        for (int i = 0; i < Math.min(2, segments.length); i++) {
            String s = segments[i];
            if (s.equals("mariadb")) {
                return MARIADB;
            }
            if (s.equals("mysql")) {
                return MYSQL;
            }
            if (s.equals("postgresql") || s.equals("postgis") || s.equals("pgsql")
                || s.startsWith("postgresql_") || s.startsWith("postgres_")) {
                return POSTGIS;
            }
        }
        return null;
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    // ==================== Rendering ====================

    /**
     * Build the SQL of a function call.
     *
     * @param function the function
     * @param args     its arguments, exactly {@link SpatialFunction#getArity()} of them
     * @return the expression
     * @throws UnsupportedSpatialFunctionException if this dialect does not support the function
     * @throws IllegalArgumentException            if the number of arguments is wrong
     */
    public SpatialExpression render(SpatialFunction function, SpatialExpression... args) {
        Objects.requireNonNull(function, "function");
        SqlTemplate template = templates.get(function);
        if (template == null) {
            throw new UnsupportedSpatialFunctionException(name, function, getUnsupportedHint(function));
        }
        int count = args == null ? 0 : args.length;
        if (count != function.getArity()) {
            throw new IllegalArgumentException(function + " takes " + function.getArity() + " argument(s), got " + count);
        }
        return template.apply(args);
    }

    /**
     * Bind a geometry as a parameter. The geometry is encoded now, in the storage format of
     * {@link #getDatabaseType()}, with its SRID (or the configured default SRID when it is 0); the SQL
     * converts the parameter to a geometry where the database needs it.
     *
     * @param geometry the geometry (not modified)
     * @return the expression
     * @throws IllegalArgumentException if the geometry is null
     * @throws io.github.geoverselabs.mybatis.geometry.exception.GeometryConversionException if encoding fails
     */
    public SpatialExpression geometry(Geometry geometry) {
        return parameterTemplate.apply(SpatialExpression.value(encode(geometry)));
    }

    /**
     * Write a geometry into the SQL text as a literal ({@code X'...'} on MySQL/MariaDB,
     * {@code CAST('...' AS geometry)} on PostGIS). The literal is produced from the encoded bytes, so
     * it is safe to use where parameters are not available, but it makes every statement text
     * different. Prefer {@link #geometry(Geometry)}.
     *
     * @param geometry the geometry (not modified)
     * @return the expression, without parameters
     * @throws IllegalArgumentException if the geometry is null
     * @throws IllegalStateException    if the dialect's strategy encodes to neither bytes nor text
     */
    public SpatialExpression geometryLiteral(Geometry geometry) {
        Object value = encode(geometry);
        String literal;
        if (value instanceof byte[] bytes) {
            literal = "X'" + HexFormat.of().withUpperCase().formatHex(bytes) + "'";
        } else if (value instanceof String text) {
            literal = "'" + text.replace("'", "''") + "'";
        } else {
            throw new IllegalStateException("Cannot write a " + value.getClass().getName() + " value as SQL literal");
        }
        return parameterTemplate.apply(SpatialExpression.sql(literal));
    }

    /**
     * Encode a geometry for binding, with the dialect's strategy.
     *
     * @param geometry the geometry (not modified)
     * @return the encoded value ({@code byte[]} for MySQL/MariaDB, hex EWKB {@code String} for PostGIS)
     */
    public Object encode(Geometry geometry) {
        if (geometry == null) {
            throw new IllegalArgumentException("Geometry parameter must not be null");
        }
        return getStrategy().convertForDatabase(geometry);
    }

    // ==================== Introspection ====================

    /**
     * Name of the dialect, used in error messages.
     *
     * @return the name
     */
    public String getName() {
        return name;
    }

    /**
     * Storage format of the database, used to encode geometry parameters.
     *
     * @return the database type
     */
    public DatabaseType getDatabaseType() {
        return databaseType;
    }

    /**
     * Strategy that encodes geometry parameters: the one given to the builder, or the built-in strategy
     * of {@link #getDatabaseType()}.
     *
     * @return the strategy
     */
    public GeometryHandlerStrategy getStrategy() {
        return strategy != null ? strategy : GeometryStrategyFactory.getStrategy(databaseType);
    }

    /**
     * Whether the dialect supports a function.
     *
     * @param function the function
     * @return true when SQL can be built for it
     */
    public boolean supports(SpatialFunction function) {
        return templates.containsKey(function);
    }

    /**
     * SQL template of a function.
     *
     * @param function the function
     * @return the template, or null when unsupported
     */
    public String getTemplate(SpatialFunction function) {
        SqlTemplate template = templates.get(function);
        return template == null ? null : template.source();
    }

    /**
     * Explanation of why a function is not supported, and what to use instead.
     *
     * @param function the function
     * @return the hint, or null for supported functions
     */
    public String getUnsupportedHint(SpatialFunction function) {
        if (supports(function)) {
            return null;
        }
        String hint = hints.get(function);
        return hint != null ? hint : "no SQL template is configured for it";
    }

    /**
     * Whether {@link SpatialFunction#RELATE} evaluates the dimension characters {@code 0}, {@code 1}
     * and {@code 2} of a DE-9IM pattern. MariaDB's {@code ST_Relate} treats them as {@code T}, so
     * {@link Spatial#relate(Object, Object, String)} refuses such patterns there.
     *
     * @return true when patterns may contain dimension characters
     */
    public boolean supportsRelateDimensions() {
        return relateDimensions;
    }

    /**
     * Template wrapping a bound geometry parameter, such as {@code CAST({0} AS geometry)}.
     *
     * @return the template
     */
    public String getParameterTemplate() {
        return parameterTemplate.source();
    }

    /**
     * Supported functions.
     *
     * @return the functions this dialect can render
     */
    public List<SpatialFunction> getSupportedFunctions() {
        return new ArrayList<>(templates.keySet());
    }

    @Override
    public String toString() {
        return name;
    }

    // ==================== Builder ====================

    /**
     * Start a new dialect without any function.
     *
     * @param name the dialect name
     * @return the builder
     */
    public static Builder builder(String name) {
        return new Builder(name);
    }

    /**
     * Start a new dialect from this one, for example to adapt the PostGIS dialect to a compatible
     * database.
     *
     * @return a builder holding this dialect's settings and templates
     */
    public Builder toBuilder() {
        Builder b = new Builder(name);
        b.databaseType = databaseType;
        b.strategy = strategy;
        b.parameterTemplate = parameterTemplate;
        b.relateDimensions = relateDimensions;
        b.templates.putAll(templates);
        b.hints.putAll(hints);
        return b;
    }

    /**
     * Builder of {@link SpatialDialect}s.
     */
    public static final class Builder {

        private String name;
        private DatabaseType databaseType = DatabaseType.MYSQL;
        private GeometryHandlerStrategy strategy;
        private SqlTemplate parameterTemplate = SqlTemplate.parse("{0}");
        private final Map<SpatialFunction, SqlTemplate> templates = new EnumMap<>(SpatialFunction.class);
        private final Map<SpatialFunction, String> hints = new EnumMap<>(SpatialFunction.class);
        private boolean relateDimensions = true;

        private Builder(String name) {
            name(name);
        }

        /**
         * Set the dialect name.
         *
         * @param name the name
         * @return this builder
         */
        public Builder name(String name) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Dialect name must not be blank");
            }
            this.name = name;
            return this;
        }

        /**
         * Storage format used to encode geometry parameters (default {@link DatabaseType#MYSQL}).
         *
         * @param databaseType the database type
         * @return this builder
         */
        public Builder databaseType(DatabaseType databaseType) {
            this.databaseType = Objects.requireNonNull(databaseType, "databaseType");
            return this;
        }

        /**
         * Strategy used to encode geometry parameters instead of the built-in strategy of
         * {@link #databaseType(DatabaseType)}.
         *
         * @param strategy the strategy, or null for the built-in one
         * @return this builder
         */
        public Builder strategy(GeometryHandlerStrategy strategy) {
            this.strategy = strategy;
            return this;
        }

        /**
         * Template wrapping a bound geometry parameter {@code {0}} (default {@code {0}}).
         *
         * @param template the template, such as {@code CAST({0} AS geometry)}
         * @return this builder
         */
        public Builder parameter(String template) {
            SqlTemplate parsed = SqlTemplate.parse(template);
            if (parsed.maxIndex() != 0) {
                throw new IllegalArgumentException("Parameter template must reference {0} only: " + template);
            }
            this.parameterTemplate = parsed;
            return this;
        }

        /**
         * Whether the database's relate function evaluates the dimension characters {@code 0},
         * {@code 1} and {@code 2} of a DE-9IM pattern (default true).
         *
         * @param relateDimensions false if it treats them as {@code T}
         * @return this builder
         */
        public Builder relateDimensions(boolean relateDimensions) {
            this.relateDimensions = relateDimensions;
            return this;
        }

        /**
         * Set the SQL template of a function.
         *
         * @param function the function
         * @param template SQL referencing the arguments as {@code {0}}, {@code {1}}, ...
         * @return this builder
         * @throws IllegalArgumentException if the template references more arguments than the function has
         */
        public Builder function(SpatialFunction function, String template) {
            Objects.requireNonNull(function, "function");
            SqlTemplate parsed = SqlTemplate.parse(template);
            if (parsed.maxIndex() >= function.getArity()) {
                throw new IllegalArgumentException("Template of " + function + " references {" + parsed.maxIndex()
                    + "} but the function has " + function.getArity() + " argument(s): " + template);
            }
            templates.put(function, parsed);
            hints.remove(function);
            return this;
        }

        /**
         * Mark a function as unsupported.
         *
         * @param function the function
         * @param hint     what to use instead, shown in the exception message
         * @return this builder
         */
        public Builder unsupported(SpatialFunction function, String hint) {
            Objects.requireNonNull(function, "function");
            templates.remove(function);
            hints.put(function, hint);
            return this;
        }

        /**
         * Build the dialect.
         *
         * @return the dialect
         */
        public SpatialDialect build() {
            return new SpatialDialect(this);
        }

        private Builder fn(SpatialFunction function, String template) {
            return function(function, template);
        }
    }

    // ==================== Built-in dialects ====================

    /** Functions with the same SQL and meaning on MySQL, MariaDB and PostGIS. */
    private static Builder common(String name) {
        return builder(name)
            .fn(EQUALS, "ST_Equals({0}, {1})")
            .fn(DISJOINT, "ST_Disjoint({0}, {1})")
            .fn(INTERSECTS, "ST_Intersects({0}, {1})")
            .fn(TOUCHES, "ST_Touches({0}, {1})")
            .fn(CROSSES, "ST_Crosses({0}, {1})")
            .fn(WITHIN, "ST_Within({0}, {1})")
            .fn(CONTAINS, "ST_Contains({0}, {1})")
            .fn(OVERLAPS, "ST_Overlaps({0}, {1})")
            .fn(DWITHIN, "(ST_Distance({0}, {1}) <= {2})")
            .fn(DISTANCE, "ST_Distance({0}, {1})")
            .fn(AREA, "ST_Area({0})")
            .fn(LENGTH, "ST_Length({0})")
            .fn(BUFFER, "ST_Buffer({0}, {1})")
            .fn(INTERSECTION, "ST_Intersection({0}, {1})")
            .fn(UNION, "ST_Union({0}, {1})")
            .fn(DIFFERENCE, "ST_Difference({0}, {1})")
            .fn(SYM_DIFFERENCE, "ST_SymDifference({0}, {1})")
            .fn(SRID, "ST_SRID({0})")
            .fn(IS_EMPTY, "ST_IsEmpty({0})")
            .fn(DIMENSION, "ST_Dimension({0})")
            .fn(AS_GEOJSON, "ST_AsGeoJSON({0}, {1})")
            .unsupported(MAKE_VALID, "%s has no ST_MakeValid; repair geometries in Java (GeometryFixer) before storing them");
    }

    private static SpatialDialect mysql() {
        // MySQL 8 refuses ST_Centroid, ST_Envelope, ST_ConvexHull and ST_Simplify for geographic SRSs:
        // compute them on the same coordinates relabelled as SRID 0 (planar, like PostGIS geometry and
        // MariaDB) and restore the SRID. For Cartesian SRIDs the relabelling changes nothing.
        String planar = "ST_SRID(ST_%s(ST_SRID({0}, 0)%s), ST_SRID({0}))";
        String hint = "MySQL has no ST_Covers or ST_Relate; use CONTAINS/WITHIN (interior only) or, for a point "
            + "and a polygon including its boundary, INTERSECTS";
        return withHints(common("MySQL")
            .databaseType(DatabaseType.MYSQL)
            // MySQL returns NULL where OGC defines false: ST_Touches of two points, ST_Overlaps of different
            // dimensions, ST_Crosses with a polygon first or a point second (crosses is symmetric, so the
            // swapped call answers polygon/line) and any empty geometry. The MBRIntersects conjunct keeps
            // the spatial index usable, which a bare COALESCE would not.
            .fn(TOUCHES, guarded(MBR, "COALESCE(ST_Touches({0}, {1}), " + FALSE_UNLESS_NULL + ")"))
            .fn(CROSSES, guarded(MBR, "COALESCE(ST_Crosses({0}, {1}), ST_Crosses({1}, {0}), "
                + FALSE_UNLESS_NULL + ")"))
            .fn(OVERLAPS, guarded(MBR, "COALESCE(ST_Overlaps({0}, {1}), " + FALSE_UNLESS_NULL + ")"))
            .fn(GEOM_FROM_TEXT, "ST_GeomFromText({0}, {1}, 'axis-order=long-lat')")
            .fn(GEOM_FROM_WKB, "ST_GeomFromWKB({0}, {1}, 'axis-order=long-lat')")
            .fn(GEOM_FROM_GEOJSON, "ST_GeomFromGeoJSON({0})")
            .fn(MAKE_POINT, "ST_SRID(Point({0}, {1}), {2})")
            .fn(SET_SRID, "ST_SRID({0}, {1})")
            .fn(TRANSFORM, "ST_Transform({0}, {1})")
            .fn(AS_TEXT, "ST_AsText({0}, 'axis-order=long-lat')")
            .fn(AS_BINARY, "ST_AsBinary({0}, 'axis-order=long-lat')")
            .fn(X, "ST_X(ST_SRID({0}, 0))")
            .fn(Y, "ST_Y(ST_SRID({0}, 0))")
            .fn(GEOMETRY_TYPE, "REPLACE(ST_GeometryType({0}), 'GEOMCOLLECTION', 'GEOMETRYCOLLECTION')")
            .fn(IS_VALID, "ST_IsValid({0})")
            .unsupported(COVERS, hint)
            .unsupported(COVERED_BY, hint)
            .unsupported(RELATE, "MySQL has no ST_Relate")
            .fn(MBR_INTERSECTS, "MBRIntersects({0}, {1})")
            // MBRContains / MBRWithin exclude boxes that only share boundary points
            .fn(MBR_CONTAINS, "MBRCovers({0}, {1})")
            .fn(MBR_WITHIN, "MBRCoveredBy({0}, {1})")
            .fn(DWITHIN_SPHERE, "(ST_Distance_Sphere({0}, {1}, " + RADIUS + ") <= {2})")
            .fn(DWITHIN_SPHEROID, "(ST_Distance(ST_SRID({0}, 4326), ST_SRID({1}, 4326)) <= {2})")
            .fn(DISTANCE_SPHERE, "ST_Distance_Sphere({0}, {1}, " + RADIUS + ")")
            .fn(DISTANCE_SPHEROID, "ST_Distance(ST_SRID({0}, 4326), ST_SRID({1}, 4326))")
            .fn(AREA_SPHEROID, "ST_Area(ST_SRID({0}, 4326))")
            .fn(LENGTH_SPHEROID, "ST_Length(ST_SRID({0}, 4326))")
            .fn(CENTROID, String.format(planar, "Centroid", ""))
            .fn(ENVELOPE, String.format(planar, "Envelope", ""))
            .fn(CONVEX_HULL, String.format(planar, "ConvexHull", ""))
            .fn(SIMPLIFY, String.format(planar, "Simplify", ", {1}"))
            .unsupported(POINT_ON_SURFACE, "MySQL has no ST_PointOnSurface; use CENTROID for convex shapes"));
    }

    private static SpatialDialect mariadb() {
        String setSrid = "ST_GeomFromWKB(ST_AsWKB(%s), %s)";
        String newer = "MariaDB (up to 11.4) has no %s";
        return withHints(common("MariaDB")
            .databaseType(DatabaseType.MYSQL)
            .fn(GEOM_FROM_TEXT, "ST_GeomFromText({0}, {1})")
            .fn(GEOM_FROM_WKB, "ST_GeomFromWKB({0}, {1})")
            // MariaDB gives GeoJSON input SRID 0 and has no ST_SRID(g, srid) setter
            .fn(GEOM_FROM_GEOJSON, String.format(setSrid, "ST_GeomFromGeoJSON({0})", "4326"))
            .fn(MAKE_POINT, String.format(setSrid, "Point({0}, {1})", "{2}"))
            .fn(SET_SRID, String.format(setSrid, "{0}", "{1}"))
            .unsupported(TRANSFORM, "MariaDB has no ST_Transform; transform coordinates in Java")
            .fn(AS_TEXT, "ST_AsText({0})")
            .fn(AS_BINARY, "ST_AsBinary({0})")
            .fn(X, "ST_X({0})")
            .fn(Y, "ST_Y({0})")
            .fn(GEOMETRY_TYPE, "ST_GeometryType({0})")
            .unsupported(IS_VALID, String.format(newer, "ST_IsValid") + "; validate in Java (Geometry.isValid())")
            // MariaDB's ST_Contains and ST_Within are true when the geometries only share boundary points,
            // ST_Overlaps is true for touching polygons and crossing lines, and ST_Crosses is NULL for
            // polygons (11.4) or true for overlapping ones (10.5). These use the DE-9IM definitions (as
            // JTS, GEOS and PostGIS do) behind an index-friendly MBR filter. MariaDB's ST_Relate reads
            // the dimension characters 0/1/2 as T, so the dimension of the interiors' intersection of two
            // lines is taken from ST_Intersection: their boundaries are points, so a line in the
            // intersection lies in both interiors.
            .relateDimensions(false)
            .fn(CONTAINS, guarded(MBR, "ST_Relate({0}, {1}, 'T*****FF*')"))
            .fn(WITHIN, guarded(MBR, "ST_Relate({0}, {1}, 'T*F**F***')"))
            .fn(CROSSES, guarded(MBR, "CASE"
                + " WHEN ST_Dimension({0}) < ST_Dimension({1}) THEN ST_Relate({0}, {1}, 'T*T******')"
                + " WHEN ST_Dimension({0}) > ST_Dimension({1}) THEN ST_Relate({0}, {1}, 'T*****T**')"
                + " WHEN ST_Dimension({0}) = 1 THEN ST_Relate({0}, {1}, 'T********')"
                + " AND ST_Dimension(ST_Intersection({0}, {1})) = 0"
                + " WHEN ST_Dimension({0}) = ST_Dimension({1}) THEN 0 END"))
            .fn(OVERLAPS, guarded(MBR, "CASE"
                + " WHEN ST_Dimension({0}) <> ST_Dimension({1}) THEN 0"
                + " WHEN ST_Dimension({0}) = 1 THEN ST_Relate({0}, {1}, 'T*T***T**')"
                + " AND ST_Dimension(ST_Intersection({0}, {1})) = 1"
                + " ELSE ST_Relate({0}, {1}, 'T*T***T**') END"))
            .fn(COVERS, guarded(MBR, "(ST_Relate({0}, {1}, 'T*****FF*') OR ST_Relate({0}, {1}, '*T****FF*')"
                + " OR ST_Relate({0}, {1}, '***T**FF*') OR ST_Relate({0}, {1}, '****T*FF*'))"))
            .fn(COVERED_BY, guarded(MBR, "(ST_Relate({0}, {1}, 'T*F**F***') OR ST_Relate({0}, {1}, '*TF**F***')"
                + " OR ST_Relate({0}, {1}, '**FT*F***') OR ST_Relate({0}, {1}, '**F*TF***'))"))
            .fn(RELATE, "ST_Relate({0}, {1}, {2})")
            .fn(MBR_INTERSECTS, "MBRIntersects({0}, {1})")
            // MBRContains includes the boundary, MBRWithin does not (and MariaDB has no MBRCoveredBy)
            .fn(MBR_CONTAINS, "MBRContains({0}, {1})")
            .fn(MBR_WITHIN, "MBRContains({1}, {0})")
            // MariaDB's default radius is 6370986 m
            .fn(DWITHIN_SPHERE, "(ST_Distance_Sphere({0}, {1}, " + RADIUS + ") <= {2})")
            .fn(DISTANCE_SPHERE, "ST_Distance_Sphere({0}, {1}, " + RADIUS + ")")
            .unsupported(DWITHIN_SPHEROID, NO_ELLIPSOID)
            .unsupported(DISTANCE_SPHEROID, NO_ELLIPSOID)
            .unsupported(AREA_SPHEROID, NO_ELLIPSOID)
            .unsupported(LENGTH_SPHEROID, NO_ELLIPSOID)
            .fn(CENTROID, "ST_Centroid({0})")
            .fn(ENVELOPE, "ST_Envelope({0})")
            .fn(CONVEX_HULL, "ST_ConvexHull({0})")
            .fn(POINT_ON_SURFACE, "ST_PointOnSurface({0})")
            .unsupported(SIMPLIFY, String.format(newer, "ST_Simplify") + "; simplify in Java (DouglasPeuckerSimplifier)"));
    }

    private static SpatialDialect postgis() {
        String geog = "CAST({%d} AS geography)";
        String a = String.format(geog, 0);
        String b = String.format(geog, 1);
        return withHints(common("PostGIS")
            .databaseType(DatabaseType.POSTGRESQL)
            .parameter("CAST({0} AS geometry)")
            .fn(GEOM_FROM_TEXT, "ST_GeomFromText({0}, {1})")
            .fn(GEOM_FROM_WKB, "ST_GeomFromWKB({0}, {1})")
            .fn(GEOM_FROM_GEOJSON, "ST_GeomFromGeoJSON({0})")
            // ST_Point(x, y, srid) needs PostGIS 3.2
            .fn(MAKE_POINT, "ST_SetSRID(ST_MakePoint({0}, {1}), {2})")
            .fn(SET_SRID, "ST_SetSRID({0}, {1})")
            .fn(TRANSFORM, "ST_Transform({0}, {1})")
            .fn(AS_TEXT, "ST_AsText({0})")
            .fn(AS_BINARY, "ST_AsBinary({0})")
            .fn(X, "ST_X({0})")
            .fn(Y, "ST_Y({0})")
            // ST_GeometryType returns 'ST_Point'
            .fn(GEOMETRY_TYPE, "GeometryType({0})")
            .fn(IS_VALID, "ST_IsValid({0})")
            .fn(COVERS, "ST_Covers({0}, {1})")
            .fn(COVERED_BY, "ST_CoveredBy({0}, {1})")
            .fn(RELATE, "ST_Relate({0}, {1}, {2})")
            .fn(MBR_INTERSECTS, "({0} && {1})")
            .fn(MBR_CONTAINS, "({0} ~ {1})")
            .fn(MBR_WITHIN, "({0} @ {1})")
            .fn(DWITHIN, "ST_DWithin({0}, {1}, {2})")
            .fn(DWITHIN_SPHERE, "ST_DWithin(" + a + ", " + b + ", {2}, false)")
            .fn(DWITHIN_SPHEROID, "ST_DWithin(" + a + ", " + b + ", {2})")
            // the radius argument of ST_DistanceSphere needs PostGIS 3.1+; the default derives the
            // mean radius from the SRID's ellipsoid
            .fn(DISTANCE_SPHERE, "ST_DistanceSphere({0}, {1})")
            .fn(DISTANCE_SPHEROID, "ST_Distance(" + a + ", " + b + ")")
            .fn(AREA_SPHEROID, "ST_Area(" + a + ")")
            .fn(LENGTH_SPHEROID, "ST_Length(" + a + ")")
            .fn(CENTROID, "ST_Centroid({0})")
            .fn(ENVELOPE, "ST_Envelope({0})")
            .fn(CONVEX_HULL, "ST_ConvexHull({0})")
            .fn(POINT_ON_SURFACE, "ST_PointOnSurface({0})")
            .fn(SIMPLIFY, "ST_Simplify({0}, {1})")
            .fn(MAKE_VALID, "ST_MakeValid({0})"));
    }

    /**
     * {@code (filter AND predicate)}: the filter is a necessary condition of the predicate that a
     * spatial index can answer, so wrapping the predicate does not cost the index.
     */
    private static String guarded(String filter, String predicate) {
        return "(" + filter + " AND " + predicate + ")";
    }

    /** Fill the dialect name into hints written as format strings. */
    private static SpatialDialect withHints(Builder builder) {
        builder.hints.replaceAll((function, hint) -> hint.contains("%s") ? String.format(hint, builder.name) : hint);
        return builder.build();
    }
}
