package io.github.geoverselabs.mybatis.geometry.spatial;

import io.github.geoverselabs.mybatis.geometry.strategy.DatabaseType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.function.Consumer;

/**
 * A database used by the tests tagged {@code database}, configured through an environment variable
 * (or a system property of the same name) holding a JDBC URL with user and password.
 */
enum TestDatabase {

    MYSQL("GEOMETRY_IT_MYSQL_URL", "com.mysql.cj.jdbc.Driver", SpatialDialect.MYSQL,
        "CREATE TABLE spatial_it_place (id INT PRIMARY KEY, name VARCHAR(32), "
            + "location POINT NOT NULL SRID 4326, area POLYGON NOT NULL SRID 4326, "
            + "SPATIAL INDEX idx_spatial_it_location (location))"),

    MARIADB("GEOMETRY_IT_MARIADB_URL", "org.mariadb.jdbc.Driver", SpatialDialect.MARIADB,
        "CREATE TABLE spatial_it_place (id INT PRIMARY KEY, name VARCHAR(32), "
            + "location POINT NOT NULL, area POLYGON NOT NULL, "
            + "SPATIAL INDEX idx_spatial_it_location (location))"),

    POSTGIS("GEOMETRY_IT_POSTGIS_URL", "org.postgresql.Driver", SpatialDialect.POSTGIS,
        "CREATE TABLE spatial_it_place (id INT PRIMARY KEY, name VARCHAR(32), "
            + "location geometry(Point, 4326) NOT NULL, area geometry(Polygon, 4326) NOT NULL);"
            + "CREATE INDEX idx_spatial_it_location ON spatial_it_place USING GIST (location)");

    private final String variable;
    private final String driver;
    private final SpatialDialect dialect;
    private final String createTable;

    TestDatabase(String variable, String driver, SpatialDialect dialect, String createTable) {
        this.variable = variable;
        this.driver = driver;
        this.dialect = dialect;
        this.createTable = createTable;
    }

    String url() {
        String url = System.getProperty(variable);
        return url != null && !url.isBlank() ? url : System.getenv(variable);
    }

    boolean isConfigured() {
        String url = url();
        return url != null && !url.isBlank();
    }

    String variable() {
        return variable;
    }

    String driver() {
        return driver;
    }

    SpatialDialect dialect() {
        return dialect;
    }

    DatabaseType databaseType() {
        return dialect.getDatabaseType();
    }

    Connection connect() throws SQLException {
        return DriverManager.getConnection(url());
    }

    /** Drop and create the test table. */
    void recreateTable(Connection connection) throws SQLException {
        try (Statement s = connection.createStatement()) {
            s.execute("DROP TABLE IF EXISTS spatial_it_place");
            for (String ddl : createTable.split(";")) {
                s.execute(ddl);
            }
        }
    }

    /** Execute a statement built from an expression, binding its parameters. */
    static PreparedStatement prepare(Connection connection, String sql, List<Object> params) throws SQLException {
        PreparedStatement ps = connection.prepareStatement(sql);
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
        return ps;
    }

    /** Run {@code SELECT expression} and hand the single-row result set to the reader. */
    static void select(Connection connection, SpatialExpression expression, Consumer<ResultSet> reader)
        throws SQLException {
        try (PreparedStatement ps = prepare(connection, "SELECT " + expression.getJdbcSql(),
            expression.getJdbcParams()); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new AssertionError("no row for " + expression);
            }
            reader.accept(rs);
        }
    }
}
