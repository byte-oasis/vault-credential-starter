package com.byteoasis.vault.credential.database.staticrole;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.function.Supplier;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.slf4j.LoggerFactory;

/**
 * The DataSource a Hikari pool uses to open new physical connections when the pool runs on a Vault static role.
 * Hikari passes in the username and password it holds; when the database refuses them (SQLState class 28, e.g.
 * {@code 28P01} after someone forced a rotation), this asks the {@link StaticCredentialRefresher} to re-read Vault
 * and, if the password changed, retries that one connection with it. The refresher has already pushed the new
 * password into the pool, so later connections use it directly.
 */
public class RetryOnAuthFailureDataSource implements DataSource {

    private static final org.slf4j.Logger log = LoggerFactory.getLogger(RetryOnAuthFailureDataSource.class);

    private final String jdbcUrl;

    private final String driverClassName;

    private final Properties baseProperties = new Properties();

    private final Supplier<StaticCredentialRefresher> refresher;

    private volatile Driver driver;

    private volatile PrintWriter logWriter;

    private volatile int loginTimeoutSeconds;

    public RetryOnAuthFailureDataSource(String jdbcUrl, String driverClassName, Properties dataSourceProperties,
            Supplier<StaticCredentialRefresher> refresher) {
        this.jdbcUrl = jdbcUrl;
        this.driverClassName = driverClassName;
        if (dataSourceProperties != null) {
            this.baseProperties.putAll(dataSourceProperties);
        }
        this.refresher = refresher;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return getConnection(null, null);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        try {
            return connect(username, password);
        }
        catch (SQLException ex) {
            if (!isAuthenticationFailure(ex)) {
                throw ex;
            }
            StaticCredentials newer;
            try {
                newer = refresher.get().refreshAfterAuthFailure(password);
            }
            catch (RuntimeException vaultFailure) {
                ex.addSuppressed(vaultFailure);
                throw ex;
            }
            if (newer == null) {
                throw ex;
            }
            log.warn("Database refused the password (SQLState {}); retrying once with the password re-read from Vault",
                    ex.getSQLState());
            return connect(newer.username(), newer.password());
        }
    }

    private Connection connect(String username, String password) throws SQLException {
        Properties props = new Properties();
        props.putAll(baseProperties);
        if (username != null) {
            props.setProperty("user", username);
        }
        if (password != null) {
            props.setProperty("password", password);
        }
        Connection connection = driver().connect(jdbcUrl, props);
        if (connection == null) {
            throw new SQLException("No JDBC driver accepts the URL " + jdbcUrl);
        }
        return connection;
    }

    private Driver driver() throws SQLException {
        Driver d = driver;
        if (d == null) {
            if (driverClassName != null && !driverClassName.isBlank()) {
                try {
                    Class.forName(driverClassName, true, Thread.currentThread().getContextClassLoader());
                }
                catch (ClassNotFoundException ex) {
                    throw new SQLException("JDBC driver class not found: " + driverClassName, ex);
                }
            }
            d = DriverManager.getDriver(jdbcUrl);
            driver = d;
        }
        return d;
    }

    /** True for SQLState class 28 (invalid authorization), e.g. PostgreSQL 28P01, anywhere in the cause chain. */
    static boolean isAuthenticationFailure(Throwable ex) {
        for (Throwable t = ex; t != null; t = (t.getCause() == t) ? null : t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("28")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public PrintWriter getLogWriter() {
        return logWriter;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
        this.logWriter = out;
    }

    @Override
    public void setLoginTimeout(int seconds) {
        this.loginTimeoutSeconds = seconds;
    }

    @Override
    public int getLoginTimeout() {
        return loginTimeoutSeconds;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("Not a wrapper for " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
