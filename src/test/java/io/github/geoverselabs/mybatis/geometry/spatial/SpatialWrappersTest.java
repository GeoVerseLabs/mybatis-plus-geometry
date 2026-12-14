package io.github.geoverselabs.mybatis.geometry.spatial;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.PrecisionModel;

import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.column;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.orderByAsc;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.orderByDesc;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.where;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpatialWrappersTest {

    private static final Point CENTER = new GeometryFactory(new PrecisionModel(), 4326)
        .createPoint(new Coordinate(121.4737, 31.2304));

    private final Spatial sp = Spatial.of(SpatialDialect.POSTGIS);

    @TableName("warehouse")
    static class Warehouse {
        private Long id;
        private Integer status;
        @TableField("geo_location")
        private Point location;
        @TableField(exist = false)
        private Double distance;

        public Long getId() {
            return id;
        }

        public Integer getStatus() {
            return status;
        }

        public Point getLocation() {
            return location;
        }

        public Double getDistance() {
            return distance;
        }
    }

    static class Unmapped {
        private Point location;

        public Point getLocation() {
            return location;
        }
    }

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Warehouse.class);
    }

    @Test
    void columnsResolveFromTableMetadata() {
        assertThat(column(Warehouse::getLocation).getSql()).isEqualTo("geo_location");
        assertThatThrownBy(() -> column(Warehouse::getDistance)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not a column");
        assertThatThrownBy(() -> column(Unmapped::getLocation)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("mapper");
    }

    @Test
    void conditionsAndOrderingInALambdaQuery() {
        LambdaQueryWrapper<Warehouse> w = Wrappers.<Warehouse>lambdaQuery()
            .eq(Warehouse::getStatus, 1)
            .func(where(sp.nearby(column(Warehouse::getLocation), CENTER, 5_000)))
            .orderByDesc(Warehouse::getId)
            .func(orderByAsc(sp.distanceSphere(column(Warehouse::getLocation), CENTER)));

        String sql = w.getCustomSqlSegment();
        assertThat(sql).startsWith("WHERE (status = #{ew.paramNameValuePairs.MPGENVAL1} AND "
            + "((geo_location && CAST(#{ew.paramNameValuePairs.MPGENVAL2} AS geometry)) AND "
            + "ST_DWithin(CAST(geo_location AS geography), "
            + "CAST(CAST(#{ew.paramNameValuePairs.MPGENVAL3} AS geometry) AS geography), "
            + "#{ew.paramNameValuePairs.MPGENVAL4}, false)))");
        assertThat(sql).endsWith("ORDER BY id DESC,"
            + "ST_DistanceSphere(geo_location, CAST(#{ew.paramNameValuePairs.MPGEOVAL1} AS geometry)) ASC");
        assertThat(w.getParamNameValuePairs()).hasSize(5);
        assertThat(w.getParamNameValuePairs().get("MPGENVAL4")).isEqualTo(5_000.0);
        assertThat(w.getParamNameValuePairs().get("MPGEOVAL1")).isEqualTo(w.getParamNameValuePairs().get("MPGENVAL3"));
    }

    @Test
    void repeatedParametersAreBoundOnce() {
        QueryWrapper<Warehouse> w = SpatialWrappers.apply(new QueryWrapper<>(),
            Spatial.of(SpatialDialect.MYSQL).touches("geo_location", CENTER));
        // MyBatis-Plus registers apply() parameters when the SQL is generated
        assertThat(w.getSqlSegment()).contains("ST_Touches(geo_location, #{ew.paramNameValuePairs.MPGENVAL1})")
            .contains("IF(geo_location IS NULL OR #{ew.paramNameValuePairs.MPGENVAL1} IS NULL, NULL, 0)");
        assertThat(w.getParamNameValuePairs()).hasSize(1);
    }

    @Test
    void nestedAndNegatedConditions() {
        LambdaQueryWrapper<Warehouse> w = Wrappers.<Warehouse>lambdaQuery()
            .and(n -> n.func(where(sp.within("geo_location", CENTER.buffer(1)))).or().eq(Warehouse::getId, 7))
            .not(n -> n.func(where(sp.isEmpty("geo_location"))));
        assertThat(w.getSqlSegment()).isEqualTo("((ST_Within(geo_location, CAST(#{ew.paramNameValuePairs.MPGENVAL1} "
            + "AS geometry)) OR id = #{ew.paramNameValuePairs.MPGENVAL2}) AND NOT (ST_IsEmpty(geo_location)))");
    }

    @Test
    void selectListAndUpdate() {
        QueryWrapper<Warehouse> q = new QueryWrapper<>();
        q.select("id", SpatialWrappers.toSql(q, sp.distanceSphere("geo_location", CENTER).as("distance")))
            .eq("status", 1);
        assertThat(q.getSqlSelect()).isEqualTo("id,ST_DistanceSphere(geo_location, "
            + "CAST(#{ew.paramNameValuePairs.MPGEOVAL1} AS geometry)) AS distance");
        assertThat(q.getSqlSegment()).isEqualTo("(status = #{ew.paramNameValuePairs.MPGENVAL1})");
        assertThat(q.getParamNameValuePairs()).containsKeys("MPGEOVAL1", "MPGENVAL1");

        LambdaUpdateWrapper<Warehouse> u = Wrappers.<Warehouse>lambdaUpdate()
            .set(Warehouse::getStatus, 0)
            .func(where(sp.dWithinSphere(column(Warehouse::getLocation), CENTER, 100)))
            .func(orderByDesc(sp.x("geo_location")));
        assertThat(u.getSqlSet()).isEqualTo("status=#{ew.paramNameValuePairs.MPGENVAL1}");
        assertThat(u.getSqlSegment()).startsWith("(ST_DWithin(CAST(geo_location AS geography)");
    }

    @Test
    void parameterNamesDoNotCollide() {
        QueryWrapper<Warehouse> q = new QueryWrapper<>();
        q.getParamNameValuePairs().put("MPGEOVAL1", "taken");
        String sql = SpatialWrappers.toSql(q, sp.distance("geo_location", CENTER));
        assertThat(sql).contains("MPGEOVAL2");
        assertThat(q.getParamNameValuePairs().get("MPGEOVAL1")).isEqualTo("taken");
    }
}
