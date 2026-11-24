package com.pokeranalytics.storage;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import org.duckdb.DuckDBConnection;
import org.springframework.jdbc.datasource.AbstractDataSource;

/**
 * One DuckDB database instance per file for the whole process, handing out
 * {@link DuckDBConnection#duplicate()}s of a single root connection — DuckDB's own way to have
 * several connections to one in-process database.
 *
 * <p>Replaces a {@code DriverManagerDataSource}, which opened the database file from scratch on
 * every {@code getConnection()}: whenever two threads did that at once (found verifying the Live
 * Session screen in a real browser — the file watcher importing new hands while the page polled
 * the API), the second open failed on Windows with "Cannot open file ... being used by another
 * process", surfacing as an error on the page and new hands never counted. Sharing one instance
 * also keeps DuckDB's in-process MVCC coordination (docs/08-storage-strategy.md) actually in one
 * process-wide place. Closed with the Spring context ({@link #close()}), which releases the file.
 */
public class DuckDbSharedDataSource extends AbstractDataSource implements AutoCloseable {

    private final String url;
    private DuckDBConnection root;

    public DuckDbSharedDataSource(String url) {
        this.url = url;
    }

    @Override
    public synchronized Connection getConnection() throws SQLException {
        if (root == null || root.isClosed()) {
            root = (DuckDBConnection) DriverManager.getConnection(url);
        }
        return root.duplicate();
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return getConnection();
    }

    @Override
    public synchronized void close() throws SQLException {
        if (root != null) {
            root.close();
            root = null;
        }
    }
}
