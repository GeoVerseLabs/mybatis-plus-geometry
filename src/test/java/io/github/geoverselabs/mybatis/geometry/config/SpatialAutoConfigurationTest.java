package io.github.geoverselabs.mybatis.geometry.config;

import io.github.geoverselabs.mybatis.geometry.spatial.Spatial;
import io.github.geoverselabs.mybatis.geometry.spatial.SpatialDialect;
import io.github.geoverselabs.mybatis.geometry.strategy.DatabaseType;
import io.github.geoverselabs.mybatis.geometry.strategy.GeometryHandlerStrategy;
import io.github.geoverselabs.mybatis.geometry.strategy.GeometryStrategyFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpatialAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(GeometryAutoConfiguration.class));

    @AfterEach
    void resetDefaults() {
        SpatialDialect.setDefault(null);
        GeometryStrategyFactory.setDefaultStrategy(null);
    }

    @Test
    void withoutDataSourceTheDialectIsMysql() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(SpatialDialect.class).hasSingleBean(Spatial.class);
            assertThat(context.getBean(SpatialDialect.class)).isSameAs(SpatialDialect.MYSQL);
            assertThat(context.getBean(Spatial.class).getDialect()).isSameAs(SpatialDialect.MYSQL);
            assertThat(SpatialDialect.getDefault()).isSameAs(SpatialDialect.MYSQL);
        });
    }

    @Test
    void configuredDialectWins() throws SQLException {
        DataSource dataSource = dataSource("PostgreSQL", "16.4");
        runner.withBean(DataSource.class, () -> dataSource)
            .withPropertyValues("mybatis.geometry.spatial-dialect=MARIADB", "mybatis.geometry.database-type=MYSQL")
            .run(context -> {
                assertThat(context.getBean(SpatialDialect.class)).isSameAs(SpatialDialect.MARIADB);
                assertThat(SpatialDialect.getDefault()).isSameAs(SpatialDialect.MARIADB);
            });
        verify(dataSource, times(0)).getConnection();
    }

    @Test
    void postgresqlDatabaseTypeMeansPostgis() {
        runner.withPropertyValues("mybatis.geometry.database-type=POSTGRESQL")
            .run(context -> {
                assertThat(context.getBean(SpatialDialect.class)).isSameAs(SpatialDialect.POSTGIS);
                assertThat(Spatial.get().getDialect()).isSameAs(SpatialDialect.POSTGIS);
            });
    }

    @Test
    void mariadbIsDetectedWithTheSameConnectionAsTheStorageType() throws SQLException {
        DataSource dataSource = dataSource("MySQL", "5.5.5-10.11.6-MariaDB");
        runner.withBean(DataSource.class, () -> dataSource)
            .run(context -> {
                assertThat(context.getBean(GeometryHandlerStrategy.class).getSupportedDatabaseType())
                    .isEqualTo(DatabaseType.MYSQL);
                assertThat(context.getBean(SpatialDialect.class)).isSameAs(SpatialDialect.MARIADB);
            });
        verify(dataSource, times(1)).getConnection();
    }

    @Test
    void mariadbIsDetectedWhenTheStorageTypeIsConfigured() throws SQLException {
        DataSource dataSource = dataSource("MariaDB", "11.4.14-MariaDB");
        runner.withBean(DataSource.class, () -> dataSource)
            .withPropertyValues("mybatis.geometry.database-type=MYSQL")
            .run(context -> assertThat(context.getBean(SpatialDialect.class)).isSameAs(SpatialDialect.MARIADB));
    }

    @Test
    void detectionFailureFallsBackToMysql() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("down"));
        runner.withBean(DataSource.class, () -> dataSource)
            .run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(SpatialDialect.class)).isSameAs(SpatialDialect.MYSQL);
            });
    }

    @Test
    void userDialectBeanIsKeptAndPublished() {
        SpatialDialect custom = SpatialDialect.POSTGIS.toBuilder().name("Custom").build();
        runner.withBean(SpatialDialect.class, () -> custom)
            .run(context -> {
                assertThat(context.getBean(SpatialDialect.class)).isSameAs(custom);
                assertThat(context.getBean(Spatial.class).getDialect()).isSameAs(custom);
                assertThat(SpatialDialect.getDefault()).isSameAs(custom);
            });
    }

    private static DataSource dataSource(String product, String version) throws SQLException {
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(metaData.getDatabaseProductName()).thenReturn(product);
        when(metaData.getDatabaseProductVersion()).thenReturn(version);
        when(metaData.getURL()).thenReturn("jdbc:unknown://h/db");
        Connection connection = mock(Connection.class);
        when(connection.getMetaData()).thenReturn(metaData);
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        return dataSource;
    }
}
