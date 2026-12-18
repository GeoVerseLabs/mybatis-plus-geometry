package io.github.geoverselabs.mybatis.geometry.spatial;

import io.github.geoverselabs.mybatis.geometry.exception.UnsupportedSpatialFunctionException;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.io.WKBReader;

import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialExpression.column;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpatialTest {

    private static final GeometryFactory GF = new GeometryFactory(new PrecisionModel(), 4326);
    private static final Point CENTER = GF.createPoint(new Coordinate(121.4737, 31.2304));

    private final Spatial mysql = Spatial.of(SpatialDialect.MYSQL);
    private final Spatial mariadb = Spatial.of(SpatialDialect.MARIADB);
    private final Spatial postgis = Spatial.of(SpatialDialect.POSTGIS);

    @Test
    void operandsAreColumnsGeometriesOrExpressions() {
        SpatialExpression e = postgis.distance("location", CENTER);
        assertThat(e.getSql()).isEqualTo("ST_Distance(location, CAST({0} AS geometry))");
        assertThat(e.getParams()).hasSize(1);

        SpatialExpression nested = postgis.area(postgis.buffer(column("w.area"), 10));
        assertThat(nested.getSql()).isEqualTo("ST_Area(ST_Buffer(w.area, {0}))");
        assertThat(nested.getParams()).containsExactly(10);

        assertThatThrownBy(() -> postgis.area(42)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> postgis.area("ST_Area(x)")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> postgis.buffer("g", "10")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> postgis.buffer("g", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void callBindsStringsAsValues() {
        SpatialExpression e = mysql.call(SpatialFunction.GEOM_FROM_TEXT, "POINT(1 2)", 4326);
        assertThat(e.getSql()).isEqualTo("ST_GeomFromText({0}, {1}, 'axis-order=long-lat')");
        assertThat(e.getParams()).containsExactly("POINT(1 2)", 4326);
        assertThat(mysql.call(SpatialFunction.AREA, CENTER).getParams()[0]).isInstanceOf(byte[].class);
    }

    @Test
    void literalInlinesTheEncodedGeometry() {
        assertThat(mysql.literal(CENTER).getSql()).matches("X'[0-9A-F]{50}'");
        assertThat(mysql.literal(CENTER).getParamCount()).isZero();
    }

    @Test
    void relateValidatesThePattern() {
        assertThat(postgis.relate("a", "b", "212101212").getParams()).containsExactly("212101212");
        assertThatThrownBy(() -> postgis.relate("a", "b", "T*")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> postgis.relate("a", "b", "T*****FF'")).isInstanceOf(IllegalArgumentException.class);
        assertThat(mariadb.relate("a", "b", "T*****FF*").getSql()).isEqualTo("ST_Relate(a, b, {0})");
        assertThatThrownBy(() -> mariadb.relate("a", "b", "1*T***T**"))
            .isInstanceOf(UnsupportedSpatialFunctionException.class).hasMessageContaining("evaluates as T");
        assertThatThrownBy(() -> mysql.relate("a", "b", "T*****FF*"))
            .isInstanceOf(UnsupportedSpatialFunctionException.class);
    }

    @Test
    void nearbyAddsAPrefilterBoxAroundTheCenter() throws Exception {
        SpatialExpression e = mysql.nearby("location", CENTER, 5_000);
        assertThat(e.getSql()).isEqualTo(
            "(MBRIntersects(location, {0}) AND (ST_Distance_Sphere(location, {1}, 6371008.7714) <= {2}))");
        assertThat(e.getParams()[2]).isEqualTo(5_000.0);

        Geometry box = new WKBReader().read(java.util.Arrays.copyOfRange((byte[]) e.getParams()[0], 4, 97));
        Envelope env = box.getEnvelopeInternal();
        assertThat(env.contains(CENTER.getCoordinate())).isTrue();
        assertThat(env.getHeight()).isBetween(0.09, 0.091);
        assertThat(box.isValid()).isTrue();

        assertThat(postgis.nearbySpheroid("location", CENTER, 5_000).getSql())
            .isEqualTo("((location && CAST({0} AS geometry)) AND ST_DWithin(CAST(location AS geography), "
                + "CAST(CAST({1} AS geometry) AS geography), {2}))");
    }

    @Test
    void nearbyLeavesOutTheBoxWhereItCannotBeBuilt() {
        Point nearPole = GF.createPoint(new Coordinate(10, 89.99));
        assertThat(mysql.nearby("location", nearPole, 5_000).getSql()).doesNotContain("MBRIntersects");
        Point antimeridian = GF.createPoint(new Coordinate(179.99, 0));
        assertThat(mysql.nearby("location", antimeridian, 5_000).getSql()).doesNotContain("MBRIntersects");
        Point projected = GF.createPoint(new Coordinate(13525318, 3661527));
        assertThat(mysql.nearby("location", projected, 5_000).getSql()).doesNotContain("MBRIntersects");
    }

    @Test
    void nearbyRejectsInvalidArguments() {
        assertThatThrownBy(() -> mysql.nearby("location", null, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mysql.nearby("location", GF.createPoint(), 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mysql.nearby("location", CENTER, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mysql.nearby("location", CENTER, Double.NaN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mariadb.nearbySpheroid("location", CENTER, 1))
            .isInstanceOf(UnsupportedSpatialFunctionException.class);
    }
}
