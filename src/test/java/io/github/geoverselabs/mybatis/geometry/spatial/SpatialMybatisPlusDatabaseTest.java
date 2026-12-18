package io.github.geoverselabs.mybatis.geometry.spatial;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.geoverselabs.mybatis.geometry.annotation.PointTableField;
import io.github.geoverselabs.mybatis.geometry.annotation.PolygonTableField;
import io.github.geoverselabs.mybatis.geometry.strategy.GeometryStrategyFactory;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialFunctionDatabaseTest.box;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialFunctionDatabaseTest.point;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.column;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.orderByAsc;
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.where;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Spatial expressions in MyBatis-Plus wrappers, run through real mappers, entities and TypeHandlers.
 */
@Tag("database")
class SpatialMybatisPlusDatabaseTest {

    private static final double LON = 121.4737;
    private static final double LAT = 31.2304;
    private static final double RADIUS = 3_000;

    @TableName(value = "spatial_it_place", autoResultMap = true)
    public static class Place {

        @TableId(type = IdType.INPUT)
        private Integer id;

        private String name;

        @PointTableField
        private Point location;

        @PolygonTableField
        private Polygon area;

        public Integer getId() {
            return id;
        }

        public void setId(Integer id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public Point getLocation() {
            return location;
        }

        public void setLocation(Point location) {
            this.location = location;
        }

        public Polygon getArea() {
            return area;
        }

        public void setArea(Polygon area) {
            this.area = area;
        }
    }

    public interface PlaceMapper extends BaseMapper<Place> {

        /** Hand-written SQL taking an expression rendered with MyBatis placeholders. */
        @Select("SELECT id FROM spatial_it_place WHERE ${where} ORDER BY id")
        List<Integer> selectIds(@Param("where") String where, @Param("params") Object[] params);
    }

    @AfterEach
    void resetDefaults() {
        SpatialDialect.setDefault(null);
        GeometryStrategyFactory.setDefaultStrategy(null);
    }

    @ParameterizedTest
    @EnumSource(TestDatabase.class)
    void spatialConditionsOrderingAndSelectInWrappers(TestDatabase db) throws Exception {
        assumeTrue(db.isConfigured(), db.variable() + " is not set");
        GeometryStrategyFactory.setDefaultStrategy(GeometryStrategyFactory.getStrategy(db.databaseType()));
        SpatialDialect.setDefault(db.dialect());
        Spatial sp = Spatial.get();
        assertThat(sp.getDialect()).isSameAs(db.dialect());

        try (Connection c = db.connect()) {
            db.recreateTable(c);
        }
        List<double[]> coordinates = SpatialFunctionDatabaseTest.randomPointsAround(LON, LAT, 120, 8_000, 7);
        List<Place> places = new ArrayList<>();
        for (int i = 0; i < coordinates.size(); i++) {
            double[] p = coordinates.get(i);
            Place place = new Place();
            place.setId(i + 1);
            place.setName("p" + (i + 1));
            place.setLocation(point(p[0], p[1]));
            place.setArea(box(p[0] - 0.002, p[1] - 0.002, p[0] + 0.002, p[1] + 0.002));
            places.add(place);
        }
        Point center = point(LON, LAT);
        List<Integer> nearestFirst = places.stream()
            .filter(p -> distance(p) <= RADIUS)
            .sorted(Comparator.comparingDouble(SpatialMybatisPlusDatabaseTest::distance))
            .map(Place::getId)
            .toList();
        assertThat(nearestFirst).hasSizeBetween(5, 60);

        try (SqlSession session = sessionFactory(db).openSession(true)) {
            PlaceMapper mapper = session.getMapper(PlaceMapper.class);
            places.forEach(mapper::insert);

            // lambda wrapper: ordinary condition, spatial condition, spatial ORDER BY
            List<Place> near = mapper.selectList(Wrappers.<Place>lambdaQuery()
                .likeRight(Place::getName, "p")
                .func(where(sp.nearby(column(Place::getLocation), center, RADIUS)))
                .func(orderByAsc(sp.distanceSphere(column(Place::getLocation), center))));
            assertThat(near).extracting(Place::getId).containsExactlyElementsOf(nearestFirst);
            for (Place p : near) {
                Place inserted = places.get(p.getId() - 1);
                assertThat(p.getLocation().getSRID()).isEqualTo(4326);
                assertThat(p.getLocation().getX()).isEqualTo(inserted.getLocation().getX());
                assertThat(p.getLocation().getY()).isEqualTo(inserted.getLocation().getY());
                assertThat(p.getArea().equalsExact(inserted.getArea())).isTrue();
            }

            // query wrapper: computed column in the select list, condition through apply
            QueryWrapper<Place> query = new QueryWrapper<>();
            query.select("id", SpatialWrappers.toSql(query, sp.distanceSphere("location", center).as("distance")));
            SpatialWrappers.apply(query, sp.dWithinSphere("location", center, RADIUS));
            query.orderByAsc("id");
            List<Map<String, Object>> rows = mapper.selectMaps(query);
            assertThat(rows).extracting(row -> ((Number) row.get("id")).intValue())
                .containsExactlyElementsOf(new TreeSet<>(nearestFirst));
            for (Map<String, Object> row : rows) {
                Place place = places.get(((Number) row.get("id")).intValue() - 1);
                assertThat(((Number) row.get("distance")).doubleValue()).isCloseTo(distance(place), within(1e-3));
            }

            // nested condition: a polygon column containing a geometry parameter, OR an ordinary condition
            Point probe = places.get(0).getLocation();
            TreeSet<Integer> expected = places.stream().filter(p -> p.getArea().contains(probe)).map(Place::getId)
                .collect(Collectors.toCollection(TreeSet::new));
            expected.add(2);
            List<Place> containing = mapper.selectList(Wrappers.<Place>lambdaQuery()
                .and(w -> w.func(where(sp.contains(column(Place::getArea), probe))).or().eq(Place::getId, 2)));
            assertThat(containing).extracting(Place::getId).containsExactlyInAnyOrderElementsOf(expected);

            // hand-written mapper SQL: ${where} with #{params[i]} placeholders
            SpatialExpression condition = sp.nearby("location", center, RADIUS);
            assertThat(mapper.selectIds(condition.render(i -> "#{params[" + i + "]}"), condition.getParams()))
                .containsExactlyElementsOf(new TreeSet<>(nearestFirst));

            // update wrapper with a spatial condition
            int updated = mapper.update(null, Wrappers.<Place>lambdaUpdate()
                .set(Place::getName, "near")
                .func(where(sp.nearby(column(Place::getLocation), center, RADIUS))));
            assertThat(updated).isEqualTo(nearestFirst.size());
            assertThat(mapper.selectList(Wrappers.<Place>lambdaQuery().eq(Place::getName, "near")))
                .extracting(Place::getId).containsExactlyInAnyOrderElementsOf(nearestFirst);

            // negated condition and a measurement compared with a number
            long far = mapper.selectCount(Wrappers.<Place>lambdaQuery()
                .func(where(sp.dWithinSphere(column(Place::getLocation), center, RADIUS).not()))
                .func(where(sp.distanceSphere(column(Place::getLocation), center).lt(1e9))));
            assertThat(far).isEqualTo(places.size() - nearestFirst.size());
        }
    }

    private static double distance(Place place) {
        return Geodesy.haversine(LON, LAT, place.getLocation().getX(), place.getLocation().getY(),
            SpatialDialect.EARTH_MEAN_RADIUS);
    }

    private static SqlSessionFactory sessionFactory(TestDatabase db) {
        UnpooledDataSource dataSource = new UnpooledDataSource(db.driver(), db.url(), new Properties());
        MybatisConfiguration configuration = new MybatisConfiguration(
            new Environment("spatial-it", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(PlaceMapper.class);
        return new MybatisSqlSessionFactoryBuilder().build(configuration);
    }
}
