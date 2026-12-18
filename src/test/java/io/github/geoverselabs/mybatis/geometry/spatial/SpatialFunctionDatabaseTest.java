package io.github.geoverselabs.mybatis.geometry.spatial;

import io.github.geoverselabs.mybatis.geometry.exception.UnsupportedSpatialFunctionException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.io.WKTReader;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialExpression.sql;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialExpression.value;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs every built-in function template on real databases and checks that each function has the
 * same meaning everywhere: coordinates in longitude/latitude order, identical spherical distances,
 * ellipsoidal results matching Vincenty's formula. Native functions are checked against each
 * database's documented semantics.
 */
@Tag("database")
class SpatialFunctionDatabaseTest {

    private static final GeometryFactory GF = new GeometryFactory(new PrecisionModel(), 4326);

    /** People's Square, Shanghai. */
    private static final double LON = 121.4737;
    private static final double LAT = 31.2304;

    /** Tiananmen, Beijing. */
    private static final double BJ_LON = 116.3975;
    private static final double BJ_LAT = 39.9087;

    private static final Polygon SQUARE = box(121, 31, 122, 32);

    // ==================== Constructors, output, accessors ====================

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void constructorsOutputAndAccessorsUseLongitudeLatitudeOrder(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        try (Connection c = db.connect()) {
            SpatialExpression fromText = sp.geomFromText("POINT(121.5 31.2)", 4326);
            assertLonLat(c, sp, fromText);
            assertThat(integer(c, sp.srid(fromText))).isEqualTo(4326);
            assertXY(read(c, sp.asText(fromText)).getCoordinate(), 121.5, 31.2);

            SpatialExpression parameter = sp.geometry(point(121.5, 31.2));
            assertLonLat(c, sp, parameter);
            assertThat(integer(c, sp.srid(parameter))).isEqualTo(4326);

            SpatialExpression made = sp.makePoint(121.5, 31.2, 4326);
            assertLonLat(c, sp, made);
            assertThat(integer(c, sp.srid(made))).isEqualTo(4326);

            SpatialExpression fromJson = sp.geomFromGeoJson("{\"type\":\"Point\",\"coordinates\":[121.5,31.2]}");
            assertLonLat(c, sp, fromJson);
            assertThat(integer(c, sp.srid(fromJson))).isEqualTo(4326);

            byte[] wkb = new WKBWriter(2, 1).write(point(121.5, 31.2));
            SpatialExpression fromWkb = sp.geomFromWkb(wkb, 4326);
            assertLonLat(c, sp, fromWkb);
            assertThat(integer(c, sp.srid(fromWkb))).isEqualTo(4326);

            SpatialExpression relabelled = sp.setSrid(parameter, 3857);
            assertThat(integer(c, sp.srid(relabelled))).isEqualTo(3857);
            assertThat(number(c, sp.x(relabelled))).isCloseTo(121.5, within(1e-9));

            Geometry fromBinary = new WKBReader(GF).read(bytes(c, sp.asBinary(parameter)));
            assertXY(fromBinary.getCoordinate(), 121.5, 31.2);

            String json = text(c, sp.asGeoJson(parameter, 6));
            assertThat(json.replace(" ", "")).contains("[121.5,31.2]");

            assertThat(text(c, sp.geometryType(parameter))).isEqualTo("POINT");
            assertThat(text(c, sp.geometryType(sp.geometry(SQUARE)))).isEqualTo("POLYGON");
            assertThat(text(c, sp.geometryType(sp.geometry(GF.createGeometryCollection(
                new Geometry[]{point(121.5, 31.2)}))))).isEqualTo("GEOMETRYCOLLECTION");
            assertThat(bool(c, sp.isEmpty(parameter))).isFalse();
            assertThat(integer(c, sp.dimension(sp.geometry(SQUARE)))).isEqualTo(2);

            if (db.dialect().supports(SpatialFunction.IS_VALID)) {
                assertThat(bool(c, sp.isValid(sp.geometry(SQUARE)))).isTrue();
                assertThat(bool(c, sp.isValid(sp.geometry(bowtie())))).isFalse();
            }
            if (db.dialect().supports(SpatialFunction.TRANSFORM)) {
                SpatialExpression mercator = sp.transform(parameter, 3857);
                assertThat(number(c, sp.x(mercator))).isCloseTo(13525318.131, within(1e-2));
            }
        }
    }

    private void assertLonLat(Connection c, Spatial sp, SpatialExpression point) throws SQLException {
        assertThat(number(c, sp.x(point))).as("x of %s", point).isCloseTo(121.5, within(1e-9));
        assertThat(number(c, sp.y(point))).as("y of %s", point).isCloseTo(31.2, within(1e-9));
    }

    // ==================== Relationships ====================

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void predicatesHaveTheSameResultOnEveryDatabase(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        Point inside = point(121.5, 31.5);
        Point onMeridianEdge = point(121, 31.5);
        Point outside = point(123, 31.5);
        Geometry crossingLine = GF.createLineString(new Coordinate[]{
            new Coordinate(120.5, 31.5), new Coordinate(121.5, 31.5)});
        Polygon overlapping = box(121.5, 31.5, 122.5, 32.5);
        Polygon sameSquareOtherStart = GF.createPolygon(new Coordinate[]{
            new Coordinate(122, 31), new Coordinate(122, 32), new Coordinate(121, 32),
            new Coordinate(121, 31), new Coordinate(122, 31)});
        try (Connection c = db.connect()) {
            check(c, sp.contains(SQUARE, inside), true);
            check(c, sp.contains(SQUARE, onMeridianEdge), false);
            check(c, sp.contains(SQUARE, outside), false);
            check(c, sp.within(inside, SQUARE), true);
            check(c, sp.within(onMeridianEdge, SQUARE), false);
            check(c, sp.intersects(SQUARE, inside), true);
            check(c, sp.intersects(SQUARE, onMeridianEdge), true);
            check(c, sp.intersects(SQUARE, outside), false);
            check(c, sp.disjoint(SQUARE, outside), true);
            check(c, sp.touches(SQUARE, onMeridianEdge), true);
            check(c, sp.touches(SQUARE, inside), false);
            check(c, sp.crosses(crossingLine, SQUARE), true);
            check(c, sp.crosses(SQUARE, crossingLine), true);
            check(c, sp.crosses(SQUARE, overlapping), false);
            check(c, sp.touches(inside, inside), false);
            check(c, sp.overlaps(SQUARE, overlapping), true);
            check(c, sp.overlaps(SQUARE, inside), false);
            check(c, sp.mbrContains(SQUARE, onMeridianEdge), true);
            check(c, sp.mbrWithin(onMeridianEdge, SQUARE), true);
            check(c, sp.spatialEquals(SQUARE, sameSquareOtherStart), true);
            check(c, sp.mbrIntersects(SQUARE, outside), false);
            check(c, sp.mbrContains(SQUARE, inside), true);
            check(c, sp.mbrWithin(inside, SQUARE), true);
            if (db.dialect().supports(SpatialFunction.COVERS)) {
                check(c, sp.covers(SQUARE, inside), true);
                check(c, sp.covers(SQUARE, onMeridianEdge), true);
                check(c, sp.covers(SQUARE, outside), false);
                check(c, sp.coveredBy(onMeridianEdge, SQUARE), true);
                check(c, sp.coveredBy(outside, SQUARE), false);
                check(c, sp.covers(SQUARE, overlapping), false);
            }
            if (db.dialect().supports(SpatialFunction.RELATE)) {
                check(c, sp.relate(SQUARE, inside, "T*****FF*"), true);
                check(c, sp.relate(SQUARE, outside, "T*****FF*"), false);
            }
            // composition: a predicate built from processed geometries
            check(c, sp.intersects(sp.envelope(crossingLine), inside), true);
            check(c, sp.contains(SQUARE, inside).and(sp.disjoint(SQUARE, outside)).not(), false);
        }
    }

    /** Pairs in Cartesian coordinates (SRID 0) with exactly representable intersections. */
    private static final String[][] PAIRS = {
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POINT(0 2)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POINT(2 2)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POINT(0 0)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POINT(5 5)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "LINESTRING(0 0,0 4)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "LINESTRING(0 1,2 2)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "LINESTRING(-2 2,2 2)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "LINESTRING(-2 2,6 2)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POLYGON((4 0,4 4,0 4,0 0,4 0))"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POLYGON((0 0,2 0,2 2,0 2,0 0))"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POLYGON((4 0,8 0,8 4,4 4,4 0))"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POLYGON((2 2,6 2,6 6,2 6,2 2))"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "POLYGON((1 1,3 1,3 3,1 3,1 1))"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "MULTIPOINT(0 0,2 2)"},
        {"POLYGON((0 0,4 0,4 4,0 4,0 0))", "MULTIPOINT(2 2,5 5)"},
        {"LINESTRING(0 0,4 4)", "POINT(0 0)"},
        {"LINESTRING(0 0,4 4)", "POINT(2 2)"},
        {"LINESTRING(0 0,4 4)", "LINESTRING(0 4,4 0)"},
        {"LINESTRING(0 0,4 4)", "LINESTRING(2 2,6 6)"},
        {"LINESTRING(0 0,4 4)", "LINESTRING(1 1,3 3)"},
        {"LINESTRING(0 0,4 4)", "LINESTRING(0 0,2 2,4 4)"},
        {"LINESTRING(0 0,4 4)", "LINESTRING(4 4,8 0)"},
        {"LINESTRING(0 0,4 4)", "MULTIPOINT(0 0,2 2)"},
        {"POINT(1 1)", "POINT(1 1)"},
        {"POINT(1 1)", "POINT(2 2)"},
        {"POINT(1 1)", "MULTIPOINT(1 1,2 2)"},
    };

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void predicatesFollowTheDe9imDefinitions(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        WKTReader reader = new WKTReader();
        List<String> mismatches = new ArrayList<>();
        try (Connection c = db.connect()) {
            for (String[] pair : PAIRS) {
                for (int order = 0; order < 2; order++) {
                    String wktA = pair[order];
                    String wktB = pair[1 - order];
                    Geometry a = reader.read(wktA);
                    Geometry b = reader.read(wktB);
                    SpatialExpression ga = sp.geomFromText(wktA, 0);
                    SpatialExpression gb = sp.geomFromText(wktB, 0);
                    for (SpatialFunction f : SpatialFunction.values()) {
                        if (!f.isPredicate() || f.getArity() != 2 || !db.dialect().supports(f)) {
                            continue;
                        }
                        boolean expected = jts(f, a, b);
                        boolean actual = bool(c, sp.call(f, ga, gb));
                        if (actual != expected) {
                            mismatches.add(f + "(" + wktA + ", " + wktB + ") = " + actual + ", expected " + expected);
                        }
                    }
                    if (db.dialect().supports(SpatialFunction.RELATE)) {
                        for (String pattern : new String[]{"T*T***T**", "FF*FF****", "T*****FF*", "0********",
                            "1*T***T**", "212101212"}) {
                            if (!db.dialect().supportsRelateDimensions() && pattern.matches(".*[012].*")) {
                                assertThatThrownBy(() -> sp.relate(ga, gb, pattern))
                                    .isInstanceOf(UnsupportedSpatialFunctionException.class);
                                continue;
                            }
                            if (bool(c, sp.relate(ga, gb, pattern)) != a.relate(b, pattern)) {
                                mismatches.add("RELATE(" + wktA + ", " + wktB + ", " + pattern + ")");
                            }
                        }
                    }
                }
            }
        }
        assertThat(mismatches).isEmpty();
    }

    private static boolean jts(SpatialFunction f, Geometry a, Geometry b) {
        return switch (f) {
            case EQUALS -> a.equalsTopo(b);
            case DISJOINT -> a.disjoint(b);
            case INTERSECTS -> a.intersects(b);
            case TOUCHES -> a.touches(b);
            case CROSSES -> a.crosses(b);
            case WITHIN -> a.within(b);
            case CONTAINS -> a.contains(b);
            case OVERLAPS -> a.overlaps(b);
            case COVERS -> a.covers(b);
            case COVERED_BY -> a.coveredBy(b);
            case MBR_INTERSECTS -> a.getEnvelopeInternal().intersects(b.getEnvelopeInternal());
            case MBR_CONTAINS -> a.getEnvelopeInternal().covers(b.getEnvelopeInternal());
            case MBR_WITHIN -> b.getEnvelopeInternal().covers(a.getEnvelopeInternal());
            default -> throw new IllegalArgumentException(f.name());
        };
    }

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void predicatesOfNullAreNull(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        SpatialExpression missing = sp.geomFromText(sql("NULL"), 0);
        SpatialExpression present = sp.geomFromText("POLYGON((0 0,4 0,4 4,0 4,0 0))", 0);
        try (Connection c = db.connect()) {
            for (SpatialFunction f : SpatialFunction.values()) {
                if (f.isPredicate() && f.getArity() == 2 && db.dialect().supports(f)) {
                    for (SpatialExpression e : List.of(sp.call(f, missing, present), sp.call(f, present, missing),
                        sp.call(f, missing, present).not())) {
                        try (PreparedStatement ps = TestDatabase.prepare(c, "SELECT " + e.getJdbcSql(),
                            e.getJdbcParams()); ResultSet rs = ps.executeQuery()) {
                            assertThat(rs.next()).isTrue();
                            assertThat(rs.getObject(1)).as("%s", e).isNull();
                        }
                    }
                }
            }
        }
    }

    // ==================== Measurement ====================

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void sphereDistanceIsIdenticalOnEveryDatabase(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        try (Connection c = db.connect()) {
            double[][] pairs = {{121.5, 31.5, 121.6, 31.6}, {LON, LAT, BJ_LON, BJ_LAT}, {179.999, 0, -179.999, 0}};
            for (double[] p : pairs) {
                Point a = point(p[0], p[1]);
                Point b = point(p[2], p[3]);
                double expected = Geodesy.haversine(p[0], p[1], p[2], p[3], SpatialDialect.EARTH_MEAN_RADIUS);
                assertThat(number(c, sp.distanceSphere(a, b))).as("sphere distance %s", a)
                    .isCloseTo(expected, within(1e-3));
                check(c, sp.dWithinSphere(a, b, expected + 0.01), true);
                check(c, sp.dWithinSphere(a, b, expected - 0.01), false);
                check(c, sp.nearby(sp.geometry(a), b, expected + 0.01), true);
                check(c, sp.nearby(sp.geometry(a), b, expected - 0.01), false);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void spheroidMeasurementsMatchVincenty(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        Point a = point(LON, LAT);
        Point b = point(BJ_LON, BJ_LAT);
        if (!db.dialect().supports(SpatialFunction.DISTANCE_SPHEROID)) {
            assertThatThrownBy(() -> sp.distanceSpheroid(a, b)).isInstanceOf(UnsupportedSpatialFunctionException.class);
            assertThatThrownBy(() -> sp.areaSpheroid(SQUARE)).isInstanceOf(UnsupportedSpatialFunctionException.class);
            assertThatThrownBy(() -> sp.nearbySpheroid("location", a, 10))
                .isInstanceOf(UnsupportedSpatialFunctionException.class);
            return;
        }
        // PostGIS uses GeographicLib (exact); MySQL approximates the geodesic (Boost.Geometry), measured
        // relative error 4e-7 at 15 km, 5e-6 at 1000 km, 1e-5 at 1500 km
        double relative = db == TestDatabase.MYSQL ? 2e-5 : 1e-9;
        try (Connection c = db.connect()) {
            double expected = Geodesy.vincenty(LON, LAT, BJ_LON, BJ_LAT);
            double distance = number(c, sp.distanceSpheroid(a, b));
            assertThat(distance).isCloseTo(expected, within(relative * expected));
            check(c, sp.dWithinSpheroid(a, b, distance + 0.001), true);
            check(c, sp.dWithinSpheroid(a, b, distance - 0.001), false);

            double near = Geodesy.vincenty(121.5, 31.5, 121.6, 31.6);
            assertThat(number(c, sp.distanceSpheroid(point(121.5, 31.5), point(121.6, 31.6))))
                .isCloseTo(near, within(Math.max(relative * near, 1e-6)));

            // GeographicLib (PostGIS geography) value for the 1° x 1° square
            assertThat(number(c, sp.areaSpheroid(SQUARE))).isCloseTo(10533592046.03, within(1e-6 * 1.0533592e10));
            Geometry diagonal = GF.createLineString(new Coordinate[]{new Coordinate(121, 31), new Coordinate(122, 32)});
            assertThat(number(c, sp.lengthSpheroid(diagonal)))
                .isCloseTo(Geodesy.vincenty(121, 31, 122, 32), within(1e-6 * 146009.75));
        }
    }

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void nativeMeasurementsFollowTheDatabase(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        Point a = point(121.5, 31.5);
        Point b = point(121.6, 31.6);
        try (Connection c = db.connect()) {
            double distance = number(c, sp.distance(a, b));
            double area = number(c, sp.area(SQUARE));
            if (db == TestDatabase.MYSQL) {
                // MySQL 8 computes on the ellipsoid for geographic SRIDs: metres
                assertThat(distance).isCloseTo(Geodesy.vincenty(121.5, 31.5, 121.6, 31.6), within(0.01));
                assertThat(area).isCloseTo(10533592046.03, within(1e-6 * 1.0533592e10));
            } else {
                // PostGIS geometry and MariaDB are planar: degrees
                assertThat(distance).isCloseTo(Math.sqrt(0.02), within(1e-12));
                assertThat(area).isCloseTo(1.0, within(1e-12));
            }
            check(c, sp.dWithin(a, b, distance * 1.000001), true);
            check(c, sp.dWithin(a, b, distance * 0.999999), false);
        }
    }

    // ==================== Processing ====================

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void processingFunctions(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        SpatialDialect dialect = db.dialect();
        try (Connection c = db.connect()) {
            Geometry centroid = read(c, sp.asText(sp.centroid(SQUARE)));
            assertXY(centroid.getCoordinate(), 121.5, 31.5);
            assertThat(integer(c, sp.srid(sp.centroid(SQUARE)))).isEqualTo(4326);

            Geometry triangle = GF.createPolygon(new Coordinate[]{new Coordinate(121, 31), new Coordinate(122, 31),
                new Coordinate(121.5, 32), new Coordinate(121, 31)});
            Geometry envelope = read(c, sp.asText(sp.envelope(triangle)));
            assertThat(envelope.getEnvelopeInternal()).isEqualTo(triangle.getEnvelopeInternal());

            Geometry multiPoint = GF.createMultiPointFromCoords(new Coordinate[]{new Coordinate(121, 31),
                new Coordinate(122, 31), new Coordinate(121.5, 32), new Coordinate(121.5, 31.5)});
            assertThat(text(c, sp.geometryType(sp.convexHull(multiPoint)))).isEqualTo("POLYGON");
            assertThat(read(c, sp.asText(sp.convexHull(multiPoint))).getNumPoints()).isEqualTo(4);

            if (dialect.supports(SpatialFunction.SIMPLIFY)) {
                Geometry zigzag = GF.createLineString(new Coordinate[]{new Coordinate(121, 31),
                    new Coordinate(121.5, 31.0001), new Coordinate(122, 31)});
                assertThat(read(c, sp.asText(sp.simplify(zigzag, 0.01))).getNumPoints()).isEqualTo(2);
            }
            if (dialect.supports(SpatialFunction.POINT_ON_SURFACE)) {
                assertThat(SQUARE.contains(read(c, sp.asText(sp.pointOnSurface(SQUARE))))).isTrue();
            }
            if (dialect.supports(SpatialFunction.MAKE_VALID)) {
                assertThat(bool(c, sp.isValid(sp.makeValid(bowtie())))).isTrue();
            }

            // MySQL buffers geographic points only, in metres; elsewhere in degrees
            double radius = db == TestDatabase.MYSQL ? 100 : 0.001;
            assertThat(text(c, sp.geometryType(sp.buffer(point(LON, LAT), radius)))).isEqualTo("POLYGON");

            Polygon overlapping = box(121.5, 31.5, 122.5, 32.5);
            Point shared = point(121.75, 31.75);
            Point firstOnly = point(121.25, 31.25);
            Point secondOnly = point(122.25, 32.25);
            check(c, sp.intersects(sp.intersection(SQUARE, overlapping), shared), true);
            check(c, sp.intersects(sp.intersection(SQUARE, overlapping), firstOnly), false);
            check(c, sp.intersects(sp.union(SQUARE, overlapping), secondOnly), true);
            check(c, sp.intersects(sp.difference(SQUARE, overlapping), shared), false);
            check(c, sp.intersects(sp.difference(SQUARE, overlapping), firstOnly), true);
            check(c, sp.intersects(sp.symDifference(SQUARE, overlapping), shared), false);
            check(c, sp.intersects(sp.symDifference(SQUARE, overlapping), secondOnly), true);
        }
    }

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void unsupportedFunctionsFailBeforeReachingTheDatabase(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        try (Connection c = db.connect()) {
            for (SpatialFunction f : SpatialFunction.values()) {
                if (!db.dialect().supports(f)) {
                    assertThatThrownBy(() -> sp.call(f, dummyArgs(f)))
                        .isInstanceOf(UnsupportedSpatialFunctionException.class)
                        .hasMessageContaining(db.dialect().getName());
                }
            }
            assertThat(c.isValid(1)).isTrue();
        }
    }

    private static Object[] dummyArgs(SpatialFunction f) {
        Object[] args = new Object[f.getArity()];
        for (int i = 0; i < args.length; i++) {
            args[i] = SpatialExpression.column("c" + i);
        }
        return args;
    }

    // ==================== Table queries ====================

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void nearbyWithBoundingBoxReturnsExactlyTheRowsWithinTheDistance(TestDatabase db) throws Exception {
        Spatial sp = open(db);
        try (Connection c = db.connect()) {
            db.recreateTable(c);
            List<double[]> points = randomPointsAround(LON, LAT, 400, 30_000, 42);
            insert(c, sp, points);
            Point center = point(LON, LAT);
            for (double metres : new double[]{0, 750, 3_000, 12_000, 25_000}) {
                TreeSet<Integer> expected = new TreeSet<>();
                for (int i = 0; i < points.size(); i++) {
                    double d = Geodesy.haversine(LON, LAT, points.get(i)[0], points.get(i)[1],
                        SpatialDialect.EARTH_MEAN_RADIUS);
                    if (d <= metres) {
                        expected.add(i + 1);
                    }
                }
                assertThat(ids(c, sp.nearby("location", center, metres))).as("nearby %s m", metres)
                    .isEqualTo(expected);
                assertThat(ids(c, sp.dWithinSphere("location", center, metres))).isEqualTo(expected);
                if (db.dialect().supports(SpatialFunction.DWITHIN_SPHEROID)) {
                    TreeSet<Integer> exact = ids(c, sp.dWithinSpheroid("location", center, metres));
                    assertThat(ids(c, sp.nearbySpheroid("location", center, metres))).isEqualTo(exact);
                    for (int i = 0; i < points.size(); i++) {
                        double d = Geodesy.vincenty(LON, LAT, points.get(i)[0], points.get(i)[1]);
                        if (Math.abs(d - metres) > 2e-5 * metres + 1e-6) {
                            assertThat(exact.contains(i + 1)).as("point %s at %s m", i + 1, d).isEqualTo(d <= metres);
                        }
                    }
                }
            }
            // a polygon column with a geometry parameter, and an ORDER BY on a distance expression
            Point probe = point(points.get(9)[0], points.get(9)[1]);
            assertThat(ids(c, sp.contains("area", probe))).contains(10);
            SpatialExpression order = sp.distanceSphere("location", center);
            SpatialExpression where = sp.nearby("location", center, 3_000);
            List<Integer> ordered = new ArrayList<>();
            List<Object> params = new ArrayList<>(where.getJdbcParams());
            params.addAll(order.getJdbcParams());
            try (PreparedStatement ps = TestDatabase.prepare(c, "SELECT id FROM spatial_it_place WHERE "
                + where.getJdbcSql() + " ORDER BY " + order.getJdbcSql(), params); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ordered.add(rs.getInt(1));
                }
            }
            List<Integer> sorted = new ArrayList<>(ordered);
            sorted.sort((x, y) -> Double.compare(
                Geodesy.haversine(LON, LAT, points.get(x - 1)[0], points.get(x - 1)[1], 6371008.7714),
                Geodesy.haversine(LON, LAT, points.get(y - 1)[0], points.get(y - 1)[1], 6371008.7714)));
            assertThat(ordered).isNotEmpty().isEqualTo(sorted);
        }
    }

    static List<double[]> randomPointsAround(double lon, double lat, int count, double maxMetres, long seed) {
        Random random = new Random(seed);
        List<double[]> points = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            points.add(Geodesy.destination(lon, lat, random.nextDouble() * 360, random.nextDouble() * maxMetres,
                SpatialDialect.EARTH_MEAN_RADIUS));
        }
        return points;
    }

    static void insert(Connection c, Spatial sp, List<double[]> points) throws SQLException {
        SpatialExpression values = sql("{0}, {1}, {2}, {3}", value(0), value(""), sp.geometry(point(0, 0)),
            sp.geometry(box(0, 0, 1, 1)));
        String insert = "INSERT INTO spatial_it_place (id, name, location, area) VALUES (" + values.getJdbcSql() + ")";
        try (PreparedStatement ps = c.prepareStatement(insert)) {
            for (int i = 0; i < points.size(); i++) {
                double[] p = points.get(i);
                SpatialExpression row = sql("{0}, {1}, {2}, {3}", value(i + 1), value("p" + (i + 1)),
                    sp.geometry(point(p[0], p[1])), sp.geometry(box(p[0] - 0.001, p[1] - 0.001, p[0] + 0.001,
                        p[1] + 0.001)));
                List<Object> params = row.getJdbcParams();
                for (int j = 0; j < params.size(); j++) {
                    ps.setObject(j + 1, params.get(j));
                }
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static TreeSet<Integer> ids(Connection c, SpatialExpression where) throws SQLException {
        TreeSet<Integer> ids = new TreeSet<>();
        try (PreparedStatement ps = TestDatabase.prepare(c, "SELECT id FROM spatial_it_place WHERE "
            + where.getJdbcSql(), where.getJdbcParams()); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ids.add(rs.getInt(1));
            }
        }
        return ids;
    }

    // ==================== Helpers ====================

    private static Spatial open(TestDatabase db) {
        assumeTrue(db.isConfigured(), db.variable() + " is not set");
        return Spatial.of(db.dialect());
    }

    static Point point(double x, double y) {
        return GF.createPoint(new Coordinate(x, y));
    }

    static Polygon box(double minX, double minY, double maxX, double maxY) {
        return GF.createPolygon(new Coordinate[]{new Coordinate(minX, minY), new Coordinate(maxX, minY),
            new Coordinate(maxX, maxY), new Coordinate(minX, maxY), new Coordinate(minX, minY)});
    }

    private static Polygon bowtie() {
        return GF.createPolygon(new Coordinate[]{new Coordinate(121, 31), new Coordinate(122, 32),
            new Coordinate(122, 31), new Coordinate(121, 32), new Coordinate(121, 31)});
    }

    private static void assertXY(Coordinate coordinate, double x, double y) {
        assertThat(coordinate.getX()).isCloseTo(x, within(1e-9));
        assertThat(coordinate.getY()).isCloseTo(y, within(1e-9));
    }

    private static void check(Connection c, SpatialExpression condition, boolean expected) throws SQLException {
        assertThat(bool(c, condition)).as("%s", condition).isEqualTo(expected);
    }

    private interface Reader<T> {
        T read(ResultSet rs) throws SQLException;
    }

    private static <T> T query(Connection c, SpatialExpression e, Reader<T> reader) throws SQLException {
        try (PreparedStatement ps = TestDatabase.prepare(c, "SELECT " + e.getJdbcSql(), e.getJdbcParams());
             ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            T value = reader.read(rs);
            assertThat(rs.wasNull()).as("NULL result of %s", e).isFalse();
            return value;
        }
    }

    private static double number(Connection c, SpatialExpression e) throws SQLException {
        return query(c, e, rs -> rs.getDouble(1));
    }

    private static int integer(Connection c, SpatialExpression e) throws SQLException {
        return query(c, e, rs -> rs.getInt(1));
    }

    private static boolean bool(Connection c, SpatialExpression e) throws SQLException {
        return query(c, e, rs -> rs.getBoolean(1));
    }

    private static String text(Connection c, SpatialExpression e) throws SQLException {
        return query(c, e, rs -> rs.getString(1));
    }

    private static byte[] bytes(Connection c, SpatialExpression e) throws SQLException {
        return query(c, e, rs -> rs.getBytes(1));
    }

    /** Parse WKT returned by the database. */
    private static Geometry read(Connection c, SpatialExpression e) throws SQLException, ParseException {
        return new WKTReader(GF).read(text(c, e));
    }
}
