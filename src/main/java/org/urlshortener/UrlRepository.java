package org.urlshortener;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

public class UrlRepository implements UrlStore {
    private static final String NEXT_ID_SQL = "SELECT nextval('url_id_seq')";
    private static final String INSERT_URL_SQL =
            "INSERT INTO urls (id, short_code, long_url) VALUES (?, ?, ?)";
    private static final String SELECT_LONG_URL_SQL =
            "SELECT long_url FROM urls WHERE short_code = ?";

    private final HikariDataSource dataSource;
    private final String base62SecretKey;
    private final long[] roundKeys;

    public UrlRepository(AppConfig appConfig) {
        this.base62SecretKey = appConfig.base62SecretKey();
        this.roundKeys = Base62Encoder.deriveRoundKeys(appConfig.base62SecretKey());

        HikariConfig hikariConfig = new HikariConfig();
        hikariConfig.setJdbcUrl(appConfig.dbUrl());
        hikariConfig.setUsername(appConfig.dbUser());
        hikariConfig.setPassword(appConfig.dbPassword());
        hikariConfig.setMaximumPoolSize(appConfig.dbPoolMaxSize());
        hikariConfig.setMinimumIdle(Math.min(5, appConfig.dbPoolMaxSize()));
        hikariConfig.setConnectionTimeout(3000);
        hikariConfig.addDataSourceProperty("options", "-c TimeZone=UTC");
        this.dataSource = new HikariDataSource(hikariConfig);
    }

    @Override
    public String save(String longUrl) throws SQLException {
        String nextIdSql = "SELECT nextval('url_id_seq')";
        String insertSql = "INSERT INTO urls (id, short_code, long_url) VALUES (?, ?, ?)";

        try (Connection conn = dataSource.getConnection()) {
            long id;
            try (PreparedStatement idStmt = conn.prepareStatement(nextIdSql);
                 ResultSet rs = idStmt.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("Failed to fetch next sequence value from url_id_seq");
                }
                id = rs.getLong(1);
            }

            String shortCode = Base62Encoder.encode(id, roundKeys);

            try (PreparedStatement insertStmt = conn.prepareStatement(insertSql)) {
                insertStmt.setLong(1, id);
                insertStmt.setString(2, shortCode);
                insertStmt.setString(3, longUrl);
                insertStmt.executeUpdate();
            }

            return shortCode;
        }
    }

    @Override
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

    @Override
    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}