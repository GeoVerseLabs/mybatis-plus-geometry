package io.github.geoverselabs.mybatis.geometry.spatial;

import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;

import java.util.List;

import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialExpression.column;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialExpression.sql;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialExpression.value;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpatialExpressionTest {

    @Test
    void columnsAcceptPlainQuotedAndQualifiedIdentifiers() {
        for (String name : List.of("location", "w.location", "geo.w.location", "`location`", "\"Location\"",
            "[location]", "lieu_géo", "a.b.c.d", "`we``ird`")) {
            SpatialExpression c = column(name);
            assertThat(c.getSql()).isEqualTo(name);
            assertThat(c.getParamCount()).isZero();
        }
    }

    @Test
    void columnsRejectSqlFragments() {
        for (String name : List.of("", " ", "location; DROP TABLE x", "a b", "f(x)", "1abc", "a.b.c.d.e",
            "location--", "`unterminated", "a.", "'text'")) {
            assertThatThrownBy(() -> column(name)).as(name).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> column(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void valuesAreBoundNeverInlined() {
        SpatialExpression v = value("x' OR 1=1 --");
        assertThat(v.getSql()).isEqualTo("{0}");
        assertThat(v.getJdbcSql()).isEqualTo("?");
        assertThat(v.getParams()).containsExactly("x' OR 1=1 --");
    }

    @Test
    void valuesRejectNullNonFiniteAndGeometry() {
        assertThatThrownBy(() -> value(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> value(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> value(Float.POSITIVE_INFINITY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> value(new GeometryFactory().createPoint(new Coordinate(1, 2))))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Spatial.geometry");
    }

    @Test
    void argumentsAreRenumberedAndSharedWhenRepeated() {
        SpatialExpression a = sql("f({0}, {1})", value(1), value(2));
        SpatialExpression b = sql("g({0})", value(3));
        SpatialExpression combined = sql("h({1}, {0}, {1})", a, b);

        assertThat(combined.getSql()).isEqualTo("h(g({0}), f({1}, {2}), g({0}))");
        assertThat(combined.getParams()).containsExactly(3, 1, 2);
        assertThat(combined.getJdbcSql()).isEqualTo("h(g(?), f(?, ?), g(?))");
        assertThat(combined.getJdbcParams()).containsExactly(3, 1, 2, 3);
        assertThat(combined.render(i -> ":p" + i)).isEqualTo("h(g(:p0), f(:p1, :p2), g(:p0))");
    }

    @Test
    void unreferencedArgumentsContributeNoParameters() {
        SpatialExpression e = sql("f({1})", value("unused"), value("used"));
        assertThat(e.getParams()).containsExactly("used");
    }

    @Test
    void onlyBracedAsciiDigitsAreReferences() {
        SpatialExpression e = sql("f('{x}', '{}', '{ 0 }', {0}, '{١}', {", value(1));
        assertThat(e.getSql()).isEqualTo("f('{x}', '{}', '{ 0 }', {0}, '{١}', {");
        assertThat(e.getParams()).containsExactly(1);
    }

    @Test
    void missingOrNullArgumentsAreRejected() {
        assertThatThrownBy(() -> sql("f({0}, {1})", value(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sql("f({0})", (SpatialExpression) null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sql(" ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void compositionAndComparison() {
        SpatialExpression p = sql("p({0})", value("a"));
        SpatialExpression q = sql("q({0})", value("b"));
        assertThat(p.and(q).getSql()).isEqualTo("(p({0}) AND q({1}))");
        assertThat(p.or(q).not().getSql()).isEqualTo("(NOT (p({0}) OR q({1})))");
        assertThat(p.gt(5).getSql()).isEqualTo("(p({0}) > {1})");
        assertThat(p.ge(5).getParams()).containsExactly("a", 5);
        assertThat(p.lt(q).getSql()).isEqualTo("(p({0}) < q({1}))");
        assertThat(p.le(1.5).getSql()).isEqualTo("(p({0}) <= {1})");
        assertThat(p.eq(0).getSql()).isEqualTo("(p({0}) = {1})");
        assertThat(p.as("distance").getSql()).isEqualTo("p({0}) AS distance");
        assertThat(p.as("\"Distance\"").getSql()).isEqualTo("p({0}) AS \"Distance\"");
        assertThatThrownBy(() -> p.as("d, password")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toStringSummarizesParameters() {
        SpatialExpression e = sql("f({0}, {1})", value(new byte[25]), value("x".repeat(100)));
        assertThat(e.toString()).startsWith("f({0}, {1}) [{0}=byte[25], {1}=xxx").endsWith("...]");
    }
}
