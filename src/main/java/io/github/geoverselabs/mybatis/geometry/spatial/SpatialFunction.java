package io.github.geoverselabs.mybatis.geometry.spatial;

/**
 * Database-neutral catalog of spatial SQL functions.
 *
 * <p>Each constant names an operation with one meaning on every database. A {@link SpatialDialect}
 * maps it to the SQL of a particular database, compensating for the differences between them
 * (function names, axis order, units, calculation model); a dialect that cannot provide the meaning
 * reports the function as unsupported instead of returning a different result. The arguments are
 * SQL expressions, in the order given for each constant.</p>
 *
 * <p>Units: functions without a suffix ({@link #DISTANCE}, {@link #AREA}, {@link #DWITHIN}, ...) are
 * the database's native calculation, whose unit depends on the database and the SRID (degrees on
 * PostGIS and MariaDB for SRID 4326, metres on MySQL 8 for geographic SRIDs). The {@code _SPHERE}
 * functions return metres on a sphere of radius {@value SpatialDialect#EARTH_MEAN_RADIUS} m on every
 * database; the {@code _SPHEROID} functions return metres on the WGS 84 ellipsoid. Both expect
 * longitude/latitude coordinates. Ellipsoidal results are exact to the nanometre on PostGIS
 * (GeographicLib); MySQL approximates the geodesic distance (relative error about 1e-6 to 2e-5,
 * up to 2e-4 near antipodal points).</p>
 *
 * @see SpatialDialect
 * @see Spatial
 */
public enum SpatialFunction {

    // ==================== Constructors ====================

    /** {@code (wkt, srid)}: geometry from WKT, always read as x = longitude, y = latitude. */
    GEOM_FROM_TEXT(Category.CONSTRUCTOR, 2),

    /** {@code (wkb, srid)}: geometry from WKB, always read as x = longitude, y = latitude. */
    GEOM_FROM_WKB(Category.CONSTRUCTOR, 2),

    /** {@code (geojson)}: geometry from a GeoJSON geometry object, with SRID 4326. */
    GEOM_FROM_GEOJSON(Category.CONSTRUCTOR, 1),

    /** {@code (x, y, srid)}: point; x is the longitude for geographic SRIDs. */
    MAKE_POINT(Category.CONSTRUCTOR, 3),

    /** {@code (geometry, srid)}: the same coordinates labelled with another SRID (no transformation). */
    SET_SRID(Category.CONSTRUCTOR, 2),

    /** {@code (geometry, srid)}: coordinates transformed to another spatial reference system. */
    TRANSFORM(Category.CONSTRUCTOR, 2),

    // ==================== Output ====================

    /** {@code (geometry)}: WKT, always x = longitude, y = latitude. */
    AS_TEXT(Category.OUTPUT, 1),

    /** {@code (geometry)}: WKB without SRID, always x = longitude, y = latitude. */
    AS_BINARY(Category.OUTPUT, 1),

    /** {@code (geometry, maxDecimalDigits)}: GeoJSON geometry object. */
    AS_GEOJSON(Category.OUTPUT, 2),

    // ==================== Accessors ====================

    /** {@code (geometry)}: SRID. */
    SRID(Category.ACCESSOR, 1),

    /** {@code (point)}: x ordinate; the longitude for geographic SRIDs (MySQL's ST_X returns the latitude). */
    X(Category.ACCESSOR, 1),

    /** {@code (point)}: y ordinate; the latitude for geographic SRIDs. */
    Y(Category.ACCESSOR, 1),

    /** {@code (geometry)}: upper-case OGC type name such as {@code POINT} or {@code GEOMETRYCOLLECTION}. */
    GEOMETRY_TYPE(Category.ACCESSOR, 1),

    /** {@code (geometry)}: whether the geometry is empty. */
    IS_EMPTY(Category.ACCESSOR, 1),

    /** {@code (geometry)}: whether the geometry is OGC-valid. */
    IS_VALID(Category.ACCESSOR, 1),

    /** {@code (geometry)}: topological dimension (0 point, 1 line, 2 polygon). */
    DIMENSION(Category.ACCESSOR, 1),

    // ==================== Relationships ====================

    /** {@code (a, b)}: a and b are spatially equal. */
    EQUALS(Category.PREDICATE, 2),

    /** {@code (a, b)}: a and b have no point in common. */
    DISJOINT(Category.PREDICATE, 2),

    /** {@code (a, b)}: a and b have at least one point in common. */
    INTERSECTS(Category.PREDICATE, 2),

    /** {@code (a, b)}: a and b touch only at their boundaries. */
    TOUCHES(Category.PREDICATE, 2),

    /** {@code (a, b)}: a and b cross (some but not all interior points in common). */
    CROSSES(Category.PREDICATE, 2),

    /** {@code (a, b)}: a lies in the interior of b (points on b's boundary only are not within). */
    WITHIN(Category.PREDICATE, 2),

    /** {@code (a, b)}: b lies in the interior of a (points on a's boundary only are not contained). */
    CONTAINS(Category.PREDICATE, 2),

    /** {@code (a, b)}: a and b overlap (same dimension, shared interior, neither contains the other). */
    OVERLAPS(Category.PREDICATE, 2),

    /** {@code (a, b)}: no point of b lies outside a (like CONTAINS, but boundary points count). */
    COVERS(Category.PREDICATE, 2),

    /** {@code (a, b)}: no point of a lies outside b (like WITHIN, but boundary points count). */
    COVERED_BY(Category.PREDICATE, 2),

    /** {@code (a, b, pattern)}: the DE-9IM intersection matrix of a and b matches the pattern. */
    RELATE(Category.PREDICATE, 3),

    /** {@code (a, b)}: the bounding boxes intersect or touch (answered by a spatial index, no exact test). */
    MBR_INTERSECTS(Category.PREDICATE, 2),

    /** {@code (a, b)}: the bounding box of a covers the bounding box of b (boundary included). */
    MBR_CONTAINS(Category.PREDICATE, 2),

    /** {@code (a, b)}: the bounding box of a is covered by the bounding box of b (boundary included). */
    MBR_WITHIN(Category.PREDICATE, 2),

    /** {@code (a, b, distance)}: native distance at most {@code distance} (native unit, see {@link #DISTANCE}). */
    DWITHIN(Category.PREDICATE, 3),

    /** {@code (a, b, metres)}: spherical distance at most {@code metres}. */
    DWITHIN_SPHERE(Category.PREDICATE, 3),

    /** {@code (a, b, metres)}: distance on the WGS 84 ellipsoid at most {@code metres}. */
    DWITHIN_SPHEROID(Category.PREDICATE, 3),

    // ==================== Measurement ====================

    /**
     * {@code (a, b)}: native minimum distance. Degrees for SRID 4326 on PostGIS and MariaDB, metres on the
     * ellipsoid for geographic SRIDs on MySQL 8, the SRS unit otherwise.
     */
    DISTANCE(Category.MEASUREMENT, 2),

    /** {@code (a, b)}: spherical distance in metres (MySQL and MariaDB: points and multipoints only). */
    DISTANCE_SPHERE(Category.MEASUREMENT, 2),

    /** {@code (a, b)}: distance in metres on the WGS 84 ellipsoid (MySQL: approximated, see above). */
    DISTANCE_SPHEROID(Category.MEASUREMENT, 2),

    /** {@code (geometry)}: native area (square degrees for SRID 4326 except on MySQL 8). */
    AREA(Category.MEASUREMENT, 1),

    /** {@code (geometry)}: area in square metres on the WGS 84 ellipsoid. */
    AREA_SPHEROID(Category.MEASUREMENT, 1),

    /** {@code (geometry)}: native length of a linear geometry. */
    LENGTH(Category.MEASUREMENT, 1),

    /** {@code (geometry)}: length in metres on the WGS 84 ellipsoid. */
    LENGTH_SPHEROID(Category.MEASUREMENT, 1),

    // ==================== Processing ====================

    /** {@code (geometry, distance)}: buffer in native units (MySQL geographic SRIDs: points only, metres). */
    BUFFER(Category.PROCESSING, 2),

    /** {@code (geometry)}: planar centroid in the geometry's coordinates. */
    CENTROID(Category.PROCESSING, 1),

    /** {@code (geometry)}: planar bounding box in the geometry's coordinates. */
    ENVELOPE(Category.PROCESSING, 1),

    /** {@code (geometry)}: planar convex hull. */
    CONVEX_HULL(Category.PROCESSING, 1),

    /** {@code (geometry)}: a point guaranteed to lie on the geometry. */
    POINT_ON_SURFACE(Category.PROCESSING, 1),

    /** {@code (geometry, tolerance)}: Douglas-Peucker simplification in the geometry's coordinates. */
    SIMPLIFY(Category.PROCESSING, 2),

    /** {@code (geometry)}: a valid geometry without losing vertices. */
    MAKE_VALID(Category.PROCESSING, 1),

    /** {@code (a, b)}: point set intersection. */
    INTERSECTION(Category.PROCESSING, 2),

    /** {@code (a, b)}: point set union. */
    UNION(Category.PROCESSING, 2),

    /** {@code (a, b)}: the part of a not in b. */
    DIFFERENCE(Category.PROCESSING, 2),

    /** {@code (a, b)}: the parts of a and b not in both. */
    SYM_DIFFERENCE(Category.PROCESSING, 2);

    /**
     * Function groups.
     */
    public enum Category {
        /** Build geometries from values. */
        CONSTRUCTOR,
        /** Convert geometries to text or binary formats. */
        OUTPUT,
        /** Read properties of a geometry. */
        ACCESSOR,
        /** Boolean relationship tests, usable as WHERE conditions. */
        PREDICATE,
        /** Distances, areas and lengths. */
        MEASUREMENT,
        /** Geometries computed from geometries. */
        PROCESSING
    }

    private final Category category;
    private final int arity;

    SpatialFunction(Category category, int arity) {
        this.category = category;
        this.arity = arity;
    }

    /**
     * The function group.
     *
     * @return the category
     */
    public Category getCategory() {
        return category;
    }

    /**
     * Number of SQL arguments.
     *
     * @return the arity
     */
    public int getArity() {
        return arity;
    }

    /**
     * Whether the function is a boolean condition usable in a WHERE clause.
     *
     * @return true for {@link Category#PREDICATE} functions
     */
    public boolean isPredicate() {
        return category == Category.PREDICATE;
    }
}
