package io.github.geoverselabs.mybatis.geometry.spatial;

import io.github.geoverselabs.mybatis.geometry.exception.UnsupportedSpatialFunctionException;
import io.github.geoverselabs.mybatis.geometry.strategy.DatabaseType;
import io.github.geoverselabs.mybatis.geometry.strategy.GeometryStrategyFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.PrecisionModel;

import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.Set;

import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialExpression.column;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialExpression.value;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpatialDialectTest {

    private static final Point POINT = new GeometryFactory(new PrecisionModel(), 4326)
        .createPoint(new Coordinate(121.5, 31.2));

    @AfterEach
    void resetDefaults() {
        SpatialDialect.setDefault(null);
        GeometryStrategyFactory.setDefaultStrategy(null);
    }

    @ParameterizedTest
    @EnumSource(SpatialDialectType.class)
    void everyFunctionRendersOrExplainsWhyNot(SpatialDialectType type) {
        SpatialDialect dialect = type.getDialect();
        for (SpatialFunction f : SpatialFunction.values()) {
            SpatialExpression[] args = new SpatialExpression[f.getArity()];
            for (int i = 0; i < args.length; i++) {
                args[i] = value(i);
            }
            if (dialect.supports(f)) {
                SpatialExpression e = dialect.render(f, args);
                // every argument appears in the SQL
                assertThat(e.getParams()).as("%s %s", type, f).containsExactlyInAnyOrder(
                    java.util.stream.IntStream.range(0, f.getArity()).boxed().toArray());
                assertThat(dialect.getUnsupportedHint(f)).isNull();
            } else {
                assertThat(dialect.getUnsupportedHint(f)).as("%s %s", type, f).isNotBlank().doesNotContain("%s");
                assertThatThrownBy(() -> dialect.render(f, args))
                    .isInstanceOf(UnsupportedSpatialFunctionException.class)
                    .satisfies(ex -> {
                        UnsupportedSpatialFunctionException u = (UnsupportedSpatialFunctionException) ex;
                        assertThat(u.getDialect()).isEqualTo(dialect.getName());
                        assertThat(u.getFunction()).isEqualTo(f);
                    });
            }
        }
    }

    @Test
    void supportMatrixMatchesTheResearchedDatabases() {
        Set<SpatialFunction> mysqlMissing = EnumSet.of(SpatialFunction.COVERS, SpatialFunction.COVERED_BY,
            SpatialFunction.RELATE, SpatialFunction.POINT_ON_SURFACE, SpatialFunction.MAKE_VALID);
        Set<SpatialFunction> mariadbMissing = EnumSet.of(SpatialFunction.TRANSFORM, SpatialFunction.IS_VALID,
            SpatialFunction.DWITHIN_SPHEROID, SpatialFunction.DISTANCE_SPHEROID, SpatialFunction.AREA_SPHEROID,
            SpatialFunction.LENGTH_SPHEROID, SpatialFunction.SIMPLIFY, SpatialFunction.MAKE_VALID);
        assertThat(EnumSet.complementOf(EnumSet.copyOf(SpatialDialect.MYSQL.getSupportedFunctions())))
            .isEqualTo(mysqlMissing);
        assertThat(EnumSet.complementOf(EnumSet.copyOf(SpatialDialect.MARIADB.getSupportedFunctions())))
            .isEqualTo(mariadbMissing);
        assertThat(SpatialDialect.POSTGIS.getSupportedFunctions()).containsExactly(SpatialFunction.values());
        assertThat(SpatialDialect.MARIADB.supportsRelateDimensions()).isFalse();
        assertThat(SpatialDialect.POSTGIS.supportsRelateDimensions()).isTrue();
    }

    @Test
    void wrongArgumentCountIsRejected() {
        assertThatThrownBy(() -> SpatialDialect.POSTGIS.render(SpatialFunction.DISTANCE, column("a")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("takes 2");
    }

    @Test
    void mysqlNormalisesAxisOrderAndSphereRadius() {
        SpatialDialect d = SpatialDialect.MYSQL;
        assertThat(d.render(SpatialFunction.GEOM_FROM_TEXT, value("POINT(121.5 31.2)"), value(4326)).getSql())
            .isEqualTo("ST_GeomFromText({0}, {1}, 'axis-order=long-lat')");
        assertThat(d.render(SpatialFunction.X, column("location")).getSql()).isEqualTo("ST_X(ST_SRID(location, 0))");
        assertThat(d.render(SpatialFunction.DISTANCE_SPHERE, column("a"), column("b")).getSql())
            .isEqualTo("ST_Distance_Sphere(a, b, 6371008.7714)");
        assertThat(d.render(SpatialFunction.CENTROID, column("g")).getSql())
            .isEqualTo("ST_SRID(ST_Centroid(ST_SRID(g, 0)), ST_SRID(g))");
    }

    @Test
    void rewrittenPredicatesKeepAnIndexableBoundingBoxTest() {
        assertThat(SpatialDialect.MYSQL.render(SpatialFunction.TOUCHES, column("a"), column("b")).getSql())
            .isEqualTo("(MBRIntersects(a, b) AND COALESCE(ST_Touches(a, b), IF(a IS NULL OR b IS NULL, NULL, 0)))");
        assertThat(SpatialDialect.MARIADB.render(SpatialFunction.CONTAINS, column("a"), column("b")).getSql())
            .isEqualTo("(MBRIntersects(a, b) AND ST_Relate(a, b, 'T*****FF*'))");
        assertThat(SpatialDialect.MYSQL.render(SpatialFunction.CONTAINS, column("a"), column("b")).getSql())
            .isEqualTo("ST_Contains(a, b)");
    }

    @Test
    void repeatedArgumentsShareTheirParameter() {
        SpatialExpression e = SpatialDialect.MYSQL.render(SpatialFunction.CROSSES, column("location"), value("g"));
        assertThat(e.getParams()).containsExactly("g");
        assertThat(e.getJdbcParams()).hasSize(4).containsOnly("g");
    }

    @Test
    void postgisCastsParametersAndUsesGeographyForMetres() {
        SpatialDialect d = SpatialDialect.POSTGIS;
        SpatialExpression g = d.geometry(POINT);
        assertThat(g.getSql()).isEqualTo("CAST({0} AS geometry)");
        assertThat(g.getParams()[0]).isInstanceOf(String.class);
        assertThat((String) g.getParams()[0]).startsWithIgnoringCase("0101000020E6100000");
        assertThat(d.render(SpatialFunction.DWITHIN_SPHERE, column("a"), column("b"), value(10)).getSql())
            .isEqualTo("ST_DWithin(CAST(a AS geography), CAST(b AS geography), {0}, false)");
        assertThat(d.geometryLiteral(POINT).getSql()).startsWithIgnoringCase("CAST('0101000020E6100000")
            .endsWith("' AS geometry)");
    }

    @Test
    void mysqlBindsTheInternalFormat() {
        SpatialExpression g = SpatialDialect.MYSQL.geometry(POINT);
        assertThat(g.getSql()).isEqualTo("{0}");
        byte[] bytes = (byte[]) g.getParams()[0];
        assertThat(bytes).hasSize(25);
        assertThat(bytes[0] & 0xff | (bytes[1] & 0xff) << 8).isEqualTo(4326);
        assertThat(SpatialDialect.MARIADB.geometryLiteral(POINT).getSql()).startsWith("X'E6100000");
    }

    @Test
    void builderValidatesTemplatesAndDerivesDialects() {
        assertThatThrownBy(() -> SpatialDialect.builder("x").function(SpatialFunction.AREA, "ST_Area({0}, {1})"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("{1}");
        assertThatThrownBy(() -> SpatialDialect.builder("x").parameter("CAST({1} AS geometry)"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpatialDialect.builder(" ")).isInstanceOf(IllegalArgumentException.class);

        SpatialDialect custom = SpatialDialect.POSTGIS.toBuilder()
            .name("Kingbase")
            .function(SpatialFunction.MAKE_VALID, "ST_MakeValid({0}, 'method=structure')")
            .unsupported(SpatialFunction.TRANSFORM, "no proj")
            .build();
        assertThat(custom.getName()).isEqualTo("Kingbase");
        assertThat(custom.getDatabaseType()).isEqualTo(DatabaseType.POSTGRESQL);
        assertThat(custom.getParameterTemplate()).isEqualTo("CAST({0} AS geometry)");
        assertThat(custom.getTemplate(SpatialFunction.MAKE_VALID)).isEqualTo("ST_MakeValid({0}, 'method=structure')");
        assertThatThrownBy(() -> custom.render(SpatialFunction.TRANSFORM, column("g"), value(3857)))
            .hasMessage("Kingbase does not support spatial function TRANSFORM: no proj");
        assertThat(SpatialDialect.POSTGIS.supports(SpatialFunction.TRANSFORM)).isTrue();
    }

    @Test
    void defaultFollowsTheGeometryStrategyUntilSet() {
        assertThat(SpatialDialect.getDefault()).isSameAs(SpatialDialect.MYSQL);
        GeometryStrategyFactory.setDefaultStrategy(GeometryStrategyFactory.getStrategy(DatabaseType.POSTGRESQL));
        assertThat(SpatialDialect.getDefault()).isSameAs(SpatialDialect.POSTGIS);
        SpatialDialect.setDefault(SpatialDialect.MARIADB);
        assertThat(SpatialDialect.getDefault()).isSameAs(SpatialDialect.MARIADB);
        assertThat(Spatial.get().getDialect()).isSameAs(SpatialDialect.MARIADB);
        SpatialDialect.setDefault(null);
        assertThat(SpatialDialect.getDefault()).isSameAs(SpatialDialect.POSTGIS);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "null", value = {
        "MySQL|8.0.46|jdbc:mysql://h/db|MYSQL",
        "MySQL|5.5.5-10.11.6-MariaDB|jdbc:mysql://h/db|MARIADB",
        "MariaDB|11.4.14-MariaDB-ubu2404|jdbc:mariadb://h/db|MARIADB",
        "PostgreSQL|16.4|jdbc:postgresql://h/db|POSTGIS",
        "Unknown|1|jdbc:p6spy:mariadb://h/db|MARIADB",
        "Unknown|1|jdbc:tracing:postgresql://h/db|POSTGIS",
        "Unknown|1|jdbc:mysql:loadbalance://h/db|MYSQL",
        "H2|2.2|jdbc:h2:mem:test;MODE=MySQL|null",
        "null|null|null|null",
    })
    void detectsTheDialectFromMetadata(String product, String version, String url, String expected)
        throws SQLException {
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(metaData.getDatabaseProductName()).thenReturn(product);
        when(metaData.getDatabaseProductVersion()).thenReturn(version);
        when(metaData.getURL()).thenReturn(url);
        SpatialDialect detected = SpatialDialect.detect(metaData);
        assertThat(detected).isSameAs(expected == null ? null : SpatialDialectType.valueOf(expected).getDialect());
    }

    @Test
    void forDatabaseTypeMapsStorageTypes() {
        assertThat(SpatialDialect.forDatabaseType(DatabaseType.POSTGRESQL)).isSameAs(SpatialDialect.POSTGIS);
        assertThat(SpatialDialect.forDatabaseType(DatabaseType.MYSQL)).isSameAs(SpatialDialect.MYSQL);
        assertThat(SpatialDialect.forDatabaseType(null)).isSameAs(SpatialDialect.MYSQL);
    }
}
