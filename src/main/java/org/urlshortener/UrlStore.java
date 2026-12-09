package org.urlshortener;

import java.sql.SQLException;
import java.util.Optional;

public interface UrlStore extends AutoCloseable {
    String save(String longUrl) throws SQLException;
    Optional<String> findLongUrl(String shortCode) throws SQLException;

    @Override
    void close();
}