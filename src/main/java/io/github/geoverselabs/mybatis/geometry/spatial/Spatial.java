package io.github.geoverselabs.mybatis.geometry.spatial;

import io.github.geoverselabs.mybatis.geometry.exception.UnsupportedSpatialFunctionException;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Polygon;

import java.util.Objects;
import java.util.regex.Pattern;

import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialFunction.*;

/**
 * Builds spatial SQL expressions for one {@link SpatialDialect}.
 *
 * <p>Geometry operands ({@code Object} parameters named {@code a}, {@code b} or {@code geometry})
 * accept:</p>
 * <ul>
 *   <li>a {@code String}: a column name such as {@code "location"} or {@code "w.location"}</li>
 *   <li>a JTS {@link Geometry}: bound as a parameter in the database's storage format, with its SRID
 *       (or the configured default SRID when it is 0)</li>
 *   <li>a {@link SpatialExpression}: a nested expression, a column of a MyBatis-Plus lambda
 *       ({@code SpatialWrappers.column(Entity::getLocation)}) or raw SQL
 *       ({@link SpatialExpression#sql(String, SpatialExpression...)})</li>
 * </ul>
 * <p>Number operands accept numbers (bound as parameters) and {@link SpatialExpression}s.</p>
 *
 * <pre>{@code
 * Spatial sp = Spatial.get();                                // default dialect
 * SpatialExpression inside = sp.contains("boundary", point);  // ST_Contains(boundary, ?)
 * SpatialExpression near = sp.nearby("location", point, 5000);
 * SpatialExpression dist = sp.distanceSphere("location", point);
 *
 * wrapper.apply(inside.getSql(), inside.getParams());        // MyBatis-Plus
 * jdbcTemplate.query("SELECT id FROM warehouse WHERE " + near.getJdbcSql(), mapper,
 *     near.getJdbcParams().toArray());                        // JDBC
 * }</pre>
 *
 * <p>Instances are immutable and thread-safe.</p>
 */
public final class Spatial {

    private static final Pattern DE9IM = Pattern.compile("[012TF*]{9}");

    private final SpatialDialect dialect;

    private Spatial(SpatialDialect dialect) {
        this.dialect = Objects.requireNonNull(dialect, "dialect");
    }

    /**
     * Expressions for the default dialect ({@link SpatialDialect#getDefault()}), resolved now.
     *
     * @return the builder
     */
    public static Spatial get() {
        return new Spatial(SpatialDialect.getDefault());
    }

    /**
     * Expressions for a dialect.
     *
     * @param dialect the dialect
     * @return the builder
     */
    public static Spatial of(SpatialDialect dialect) {
        return new Spatial(dialect);
    }

    /**
     * The dialect.
     *
     * @return the dialect
     */
    public SpatialDialect getDialect() {
        return dialect;
    }

    // ==================== Operands ====================

    /**
     * A column reference.
     *
     * @param name the column name, optionally qualified
     * @return the expression
     * @see SpatialExpression#column(String)
     */
    public static SpatialExpression column(String name) {
        return SpatialExpression.column(name);
    }

    /**
     * A bound parameter holding a plain value.
     *
     * @param value the value
     * @return the expression
     * @see SpatialExpression#value(Object)
     */
    public static SpatialExpression value(Object value) {
        return SpatialExpression.value(value);
    }

    /**
     * A geometry bound as a parameter.
     *
     * @param geometry the geometry (not modified)
     * @return the expression
     * @see SpatialDialect#geometry(Geometry)
     */
    public SpatialExpression geometry(Geometry geometry) {
        return dialect.geometry(geometry);
    }

    /**
     * A geometry written into the SQL text, for places that cannot take parameters.
     *
     * @param geometry the geometry (not modified)
     * @return the expression
     * @see SpatialDialect#geometryLiteral(Geometry)
     */
    public SpatialExpression literal(Geometry geometry) {
        return dialect.geometryLiteral(geometry);
    }

    /**
     * Call any function. Operands: {@link SpatialExpression}s are used as given, geometries are bound
     * with {@link #geometry(Geometry)}, any other value is bound as a parameter (a {@code String} is a
     * value here, not a column; wrap columns with {@link #column(String)}).
     *
     * @param function the function
     * @param operands its operands
     * @return the expression
     * @throws io.github.geoverselabs.mybatis.geometry.exception.UnsupportedSpatialFunctionException
     *     if the dialect does not support the function
     */
    public SpatialExpression call(SpatialFunction function, Object... operands) {
        SpatialExpression[] args = new SpatialExpression[operands == null ? 0 : operands.length];
        for (int i = 0; i < args.length; i++) {
            Object o = operands[i];
            if (o instanceof SpatialExpression e) {
                args[i] = e;
            } else if (o instanceof Geometry g) {
                args[i] = geometry(g);
            } else {
                args[i] = SpatialExpression.value(o);
            }
        }
        return dialect.render(function, args);
    }

    private SpatialExpression fn(SpatialFunction function, SpatialExpression... args) {
        return dialect.render(function, args);
    }

    private SpatialExpression geom(Object operand) {
        if (operand instanceof SpatialExpression e) {
            return e;
        }
        if (operand instanceof Geometry g) {
            return geometry(g);
        }
        if (operand instanceof CharSequence name) {
            return SpatialExpression.column(name.toString());
        }
        throw new IllegalArgumentException("Geometry operand must be a column name, a Geometry or a "
            + "SpatialExpression, got " + (operand == null ? "null" : operand.getClass().getName()));
    }

    private static SpatialExpression num(Object operand) {
        if (operand instanceof SpatialExpression e) {
            return e;
        }
        if (operand instanceof Number) {
            return SpatialExpression.value(operand);
        }
        throw new IllegalArgumentException("Numeric operand must be a Number or a SpatialExpression, got "
            + (operand == null ? "null" : operand.getClass().getName()));
    }

    private static SpatialExpression val(Object operand) {
        return operand instanceof SpatialExpression e ? e : SpatialExpression.value(operand);
    }

    // ==================== Constructors ====================

    /**
     * Geometry from WKT; coordinates are read as x = longitude, y = latitude on every database.
     *
     * @param wkt  the WKT as a {@code String} value, or an expression
     * @param srid the SRID
     * @return the expression
     */
    public SpatialExpression geomFromText(Object wkt, int srid) {
        return fn(GEOM_FROM_TEXT, val(wkt), SpatialExpression.value(srid));
    }

    /**
     * Geometry from WKB; coordinates are read as x = longitude, y = latitude on every database.
     *
     * @param wkb  the WKB as a {@code byte[]} value, or an expression
     * @param srid the SRID
     * @return the expression
     */
    public SpatialExpression geomFromWkb(Object wkb, int srid) {
        return fn(GEOM_FROM_WKB, val(wkb), SpatialExpression.value(srid));
    }

    /**
     * Geometry with SRID 4326 from a GeoJSON geometry object.
     *
     * @param geoJson the GeoJSON as a {@code String} value, or an expression
     * @return the expression
     */
    public SpatialExpression geomFromGeoJson(Object geoJson) {
        return fn(GEOM_FROM_GEOJSON, val(geoJson));
    }

    /**
     * Point from ordinates; x is the longitude for geographic SRIDs.
     *
     * @param x    the x ordinate: a number or an expression
     * @param y    the y ordinate: a number or an expression
     * @param srid the SRID
     * @return the expression
     */
    public SpatialExpression makePoint(Object x, Object y, int srid) {
        return fn(MAKE_POINT, num(x), num(y), SpatialExpression.value(srid));
    }

    /**
     * The same coordinates labelled with another SRID.
     *
     * @param geometry the geometry operand
     * @param srid     the new SRID
     * @return the expression
     */
    public SpatialExpression setSrid(Object geometry, int srid) {
        return fn(SET_SRID, geom(geometry), SpatialExpression.value(srid));
    }

    /**
     * Coordinates transformed to another spatial reference system.
     *
     * @param geometry the geometry operand
     * @param srid     the target SRID
     * @return the expression
     */
    public SpatialExpression transform(Object geometry, int srid) {
        return fn(TRANSFORM, geom(geometry), SpatialExpression.value(srid));
    }

    // ==================== Output ====================

    /**
     * WKT, x = longitude, y = latitude.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression asText(Object geometry) {
        return fn(AS_TEXT, geom(geometry));
    }

    /**
     * WKB without SRID, x = longitude, y = latitude.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression asBinary(Object geometry) {
        return fn(AS_BINARY, geom(geometry));
    }

    /**
     * GeoJSON geometry object.
     *
     * @param geometry         the geometry operand
     * @param maxDecimalDigits decimal places of the coordinates
     * @return the expression
     */
    public SpatialExpression asGeoJson(Object geometry, int maxDecimalDigits) {
        return fn(AS_GEOJSON, geom(geometry), SpatialExpression.value(maxDecimalDigits));
    }

    // ==================== Accessors ====================

    /**
     * SRID.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression srid(Object geometry) {
        return fn(SRID, geom(geometry));
    }

    /**
     * X ordinate of a point: the longitude for geographic SRIDs on every database.
     *
     * @param point the point operand
     * @return the expression
     */
    public SpatialExpression x(Object point) {
        return fn(X, geom(point));
    }

    /**
     * Y ordinate of a point: the latitude for geographic SRIDs on every database.
     *
     * @param point the point operand
     * @return the expression
     */
    public SpatialExpression y(Object point) {
        return fn(Y, geom(point));
    }

    /**
     * Upper-case OGC geometry type name.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression geometryType(Object geometry) {
        return fn(GEOMETRY_TYPE, geom(geometry));
    }

    /**
     * Whether the geometry is empty.
     *
     * @param geometry the geometry operand
     * @return the condition
     */
    public SpatialExpression isEmpty(Object geometry) {
        return fn(IS_EMPTY, geom(geometry));
    }

    /**
     * Whether the geometry is OGC-valid.
     *
     * @param geometry the geometry operand
     * @return the condition
     */
    public SpatialExpression isValid(Object geometry) {
        return fn(IS_VALID, geom(geometry));
    }

    /**
     * Topological dimension.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression dimension(Object geometry) {
        return fn(DIMENSION, geom(geometry));
    }

    // ==================== Relationships ====================

    /**
     * {@code a} and {@code b} are spatially equal ({@link SpatialFunction#EQUALS}).
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression spatialEquals(Object a, Object b) {
        return fn(EQUALS, geom(a), geom(b));
    }

    /**
     * {@code a} and {@code b} have no point in common.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression disjoint(Object a, Object b) {
        return fn(DISJOINT, geom(a), geom(b));
    }

    /**
     * {@code a} and {@code b} have at least one point in common.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression intersects(Object a, Object b) {
        return fn(INTERSECTS, geom(a), geom(b));
    }

    /**
     * {@code a} and {@code b} touch only at their boundaries.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression touches(Object a, Object b) {
        return fn(TOUCHES, geom(a), geom(b));
    }

    /**
     * {@code a} and {@code b} cross.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression crosses(Object a, Object b) {
        return fn(CROSSES, geom(a), geom(b));
    }

    /**
     * {@code a} lies in the interior of {@code b}.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression within(Object a, Object b) {
        return fn(WITHIN, geom(a), geom(b));
    }

    /**
     * {@code b} lies in the interior of {@code a}.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression contains(Object a, Object b) {
        return fn(CONTAINS, geom(a), geom(b));
    }

    /**
     * {@code a} and {@code b} overlap.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression overlaps(Object a, Object b) {
        return fn(OVERLAPS, geom(a), geom(b));
    }

    /**
     * No point of {@code b} lies outside {@code a} (boundary points count, unlike {@link #contains}).
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression covers(Object a, Object b) {
        return fn(COVERS, geom(a), geom(b));
    }

    /**
     * No point of {@code a} lies outside {@code b} (boundary points count, unlike {@link #within}).
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression coveredBy(Object a, Object b) {
        return fn(COVERED_BY, geom(a), geom(b));
    }

    /**
     * The DE-9IM matrix of {@code a} and {@code b} matches a pattern.
     *
     * @param a       the first geometry operand
     * @param b       the second geometry operand
     * @param pattern nine characters of {@code 0 1 2 T F *}
     * @return the condition
     * @throws io.github.geoverselabs.mybatis.geometry.exception.UnsupportedSpatialFunctionException
     *     if the dialect does not support the function, or the pattern has dimension characters and
     *     the dialect cannot evaluate them ({@link SpatialDialect#supportsRelateDimensions()})
     */
    public SpatialExpression relate(Object a, Object b, String pattern) {
        if (pattern == null || !DE9IM.matcher(pattern).matches()) {
            throw new IllegalArgumentException("Not a DE-9IM pattern: " + pattern);
        }
        if (!dialect.supportsRelateDimensions() && pattern.matches(".*[012].*")) {
            throw new UnsupportedSpatialFunctionException(dialect.getName(), RELATE, "the pattern " + pattern
                + " has dimension characters (0, 1, 2), which " + dialect.getName() + " evaluates as T");
        }
        return fn(RELATE, geom(a), geom(b), SpatialExpression.value(pattern));
    }

    /**
     * Bounding boxes intersect.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression mbrIntersects(Object a, Object b) {
        return fn(MBR_INTERSECTS, geom(a), geom(b));
    }

    /**
     * The bounding box of {@code a} contains the bounding box of {@code b}.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression mbrContains(Object a, Object b) {
        return fn(MBR_CONTAINS, geom(a), geom(b));
    }

    /**
     * The bounding box of {@code a} is within the bounding box of {@code b}.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the condition
     */
    public SpatialExpression mbrWithin(Object a, Object b) {
        return fn(MBR_WITHIN, geom(a), geom(b));
    }

    // ==================== Distance conditions ====================

    /**
     * Native distance at most {@code distance} (unit of {@link #distance}).
     *
     * @param a        the first geometry operand
     * @param b        the second geometry operand
     * @param distance a number or an expression
     * @return the condition
     */
    public SpatialExpression dWithin(Object a, Object b, Object distance) {
        return fn(DWITHIN, geom(a), geom(b), num(distance));
    }

    /**
     * Spherical distance at most {@code metres}.
     *
     * @param a      the first geometry operand
     * @param b      the second geometry operand
     * @param metres a number or an expression
     * @return the condition
     */
    public SpatialExpression dWithinSphere(Object a, Object b, Object metres) {
        return fn(DWITHIN_SPHERE, geom(a), geom(b), num(metres));
    }

    /**
     * Distance on the WGS 84 ellipsoid at most {@code metres}.
     *
     * @param a      the first geometry operand
     * @param b      the second geometry operand
     * @param metres a number or an expression
     * @return the condition
     */
    public SpatialExpression dWithinSpheroid(Object a, Object b, Object metres) {
        return fn(DWITHIN_SPHEROID, geom(a), geom(b), num(metres));
    }

    /**
     * Geometries within {@code metres} of a longitude/latitude geometry on the sphere, with a bounding
     * box condition that lets the database use a spatial index:
     * {@code MBR_INTERSECTS(geometry, box) AND DWITHIN_SPHERE(geometry, center, metres)}. The box is
     * left out when it would reach a pole or cross the antimeridian; the result is the same, only
     * slower.
     *
     * @param geometry the geometry operand, normally an indexed column
     * @param center   the longitude/latitude geometry to measure from (a point on MySQL and MariaDB)
     * @param metres   the distance in metres
     * @return the condition
     */
    public SpatialExpression nearby(Object geometry, Geometry center, double metres) {
        return near(geometry, center, metres, DWITHIN_SPHERE);
    }

    /**
     * Like {@link #nearby(Object, Geometry, double)}, with distances on the WGS 84 ellipsoid.
     *
     * @param geometry the geometry operand, normally an indexed column
     * @param center   the longitude/latitude geometry to measure from
     * @param metres   the distance in metres
     * @return the condition
     */
    public SpatialExpression nearbySpheroid(Object geometry, Geometry center, double metres) {
        return near(geometry, center, metres, DWITHIN_SPHEROID);
    }

    private SpatialExpression near(Object geometry, Geometry center, double metres, SpatialFunction exact) {
        if (center == null || center.isEmpty()) {
            throw new IllegalArgumentException("Center geometry must not be null or empty");
        }
        if (!(metres >= 0) || Double.isInfinite(metres)) {
            throw new IllegalArgumentException("Distance must be a finite, non-negative number of metres: " + metres);
        }
        SpatialExpression g = geom(geometry);
        SpatialExpression condition = fn(exact, g, geometry(center), SpatialExpression.value(metres));
        Envelope box = GeodeticBounds.expand(center.getEnvelopeInternal(), metres);
        if (box == null || !dialect.supports(MBR_INTERSECTS)) {
            return condition;
        }
        SpatialExpression prefilter = fn(MBR_INTERSECTS, g, geometry(boxPolygon(center, box)));
        return SpatialExpression.sql("({0} AND {1})", prefilter, condition);
    }

    /** Counter-clockwise box polygon with the SRID of the center. */
    private static Polygon boxPolygon(Geometry center, Envelope box) {
        Coordinate[] ring = {
            new Coordinate(box.getMinX(), box.getMinY()),
            new Coordinate(box.getMaxX(), box.getMinY()),
            new Coordinate(box.getMaxX(), box.getMaxY()),
            new Coordinate(box.getMinX(), box.getMaxY()),
            new Coordinate(box.getMinX(), box.getMinY())
        };
        Polygon polygon = center.getFactory().createPolygon(ring);
        polygon.setSRID(center.getSRID());
        return polygon;
    }

    // ==================== Measurement ====================

    /**
     * Native minimum distance; see {@link SpatialFunction#DISTANCE} for the unit.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the expression
     */
    public SpatialExpression distance(Object a, Object b) {
        return fn(DISTANCE, geom(a), geom(b));
    }

    /**
     * Spherical distance in metres, identical on every database.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the expression
     */
    public SpatialExpression distanceSphere(Object a, Object b) {
        return fn(DISTANCE_SPHERE, geom(a), geom(b));
    }

    /**
     * Distance in metres on the WGS 84 ellipsoid.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the expression
     */
    public SpatialExpression distanceSpheroid(Object a, Object b) {
        return fn(DISTANCE_SPHEROID, geom(a), geom(b));
    }

    /**
     * Native area.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression area(Object geometry) {
        return fn(AREA, geom(geometry));
    }

    /**
     * Area in square metres on the WGS 84 ellipsoid.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression areaSpheroid(Object geometry) {
        return fn(AREA_SPHEROID, geom(geometry));
    }

    /**
     * Native length.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression length(Object geometry) {
        return fn(LENGTH, geom(geometry));
    }

    /**
     * Length in metres on the WGS 84 ellipsoid.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression lengthSpheroid(Object geometry) {
        return fn(LENGTH_SPHEROID, geom(geometry));
    }

    // ==================== Processing ====================

    /**
     * Buffer in native units.
     *
     * @param geometry the geometry operand
     * @param distance a number or an expression
     * @return the expression
     */
    public SpatialExpression buffer(Object geometry, Object distance) {
        return fn(BUFFER, geom(geometry), num(distance));
    }

    /**
     * Planar centroid.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression centroid(Object geometry) {
        return fn(CENTROID, geom(geometry));
    }

    /**
     * Planar bounding box.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression envelope(Object geometry) {
        return fn(ENVELOPE, geom(geometry));
    }

    /**
     * Planar convex hull.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression convexHull(Object geometry) {
        return fn(CONVEX_HULL, geom(geometry));
    }

    /**
     * A point on the geometry.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression pointOnSurface(Object geometry) {
        return fn(POINT_ON_SURFACE, geom(geometry));
    }

    /**
     * Douglas-Peucker simplification.
     *
     * @param geometry  the geometry operand
     * @param tolerance a number or an expression, in the geometry's coordinate unit
     * @return the expression
     */
    public SpatialExpression simplify(Object geometry, Object tolerance) {
        return fn(SIMPLIFY, geom(geometry), num(tolerance));
    }

    /**
     * A valid version of the geometry.
     *
     * @param geometry the geometry operand
     * @return the expression
     */
    public SpatialExpression makeValid(Object geometry) {
        return fn(MAKE_VALID, geom(geometry));
    }

    /**
     * Point set intersection.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the expression
     */
    public SpatialExpression intersection(Object a, Object b) {
        return fn(INTERSECTION, geom(a), geom(b));
    }

    /**
     * Point set union.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the expression
     */
    public SpatialExpression union(Object a, Object b) {
        return fn(UNION, geom(a), geom(b));
    }

    /**
     * The part of {@code a} not in {@code b}.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the expression
     */
    public SpatialExpression difference(Object a, Object b) {
        return fn(DIFFERENCE, geom(a), geom(b));
    }

    /**
     * The parts of {@code a} and {@code b} not in both.
     *
     * @param a the first geometry operand
     * @param b the second geometry operand
     * @return the expression
     */
    public SpatialExpression symDifference(Object a, Object b) {
        return fn(SYM_DIFFERENCE, geom(a), geom(b));
    }

    @Override
    public String toString() {
        return "Spatial[" + dialect.getName() + "]";
    }
}
