package org.example;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

public class UrlRepository {
    private final HikariDataSource dataSource;
    private static final String DB_URL = "jdbc:postgresql://localhost:5432/shortener";
    private static final String DB_USER = "postgres";
    private static final String DB_PASS = "postgres";

    public UrlRepository() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(DB_URL);
        config.setUsername(DB_USER);
        config.setPassword(DB_PASS);
        config.setMaximumPoolSize(20);
        config.setMinimumIdle(5);
        config.setConnectionTimeout(3000);
        config.addDataSourceProperty("options", "-c timezone=Asia/Kolkata");
        this.dataSource = new HikariDataSource(config);
    }

    /*private Connection getConnection() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASS);
    }*/

    public String save(String longUrl) throws SQLException {
        String nextIdSql = "SELECT nextval('url_id_seq')";
        String insertSql = "INSERT INTO urls (id, short_code, long_url) VALUES (?, ?, ?)";

        try (Connection conn = dataSource.getConnection()) {
            long id;
            try (PreparedStatement idStmt = conn.prepareStatement(nextIdSql);
                 ResultSet rs = idStmt.executeQuery()) {
                rs.next();
                id = rs.getLong(1);
            }

            String shortCode = Base62Encoder.encode(id);

            try (PreparedStatement insertStmt = conn.prepareStatement(insertSql)) {
                insertStmt.setLong(1, id);
                insertStmt.setString(2, shortCode);
                insertStmt.setString(3, longUrl);
                insertStmt.executeUpdate();
            }

            return shortCode;
        }
    }

    public Optional<String> findLongUrl(String shortCode) throws SQLException {
        String selectSql = "SELECT long_url FROM urls WHERE short_code = ?";

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(selectSql)) {
            stmt.setString(1, shortCode);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(rs.getString("long_url"));
                }
                return Optional.empty();
            }
        }
    }
}