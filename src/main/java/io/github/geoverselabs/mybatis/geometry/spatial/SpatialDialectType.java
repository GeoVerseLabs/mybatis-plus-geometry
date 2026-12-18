package io.github.geoverselabs.mybatis.geometry.spatial;

/**
 * Built-in spatial dialects, for configuration ({@code mybatis.geometry.spatial-dialect}).
 */
public enum SpatialDialectType {

    /** MySQL 8.0+: {@link SpatialDialect#MYSQL}. */
    MYSQL,

    /** MariaDB 10.5+: {@link SpatialDialect#MARIADB}. */
    MARIADB,

    /** PostgreSQL with PostGIS 3.0+: {@link SpatialDialect#POSTGIS}. */
    POSTGIS;

    /**
     * The built-in dialect.
     *
     * @return the dialect
     */
    public SpatialDialect getDialect() {
        return switch (this) {
            case MYSQL -> SpatialDialect.MYSQL;
            case MARIADB -> SpatialDialect.MARIADB;
            case POSTGIS -> SpatialDialect.POSTGIS;
        };
    }
}
