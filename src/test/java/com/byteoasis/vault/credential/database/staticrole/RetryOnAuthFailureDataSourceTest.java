package com.byteoasis.vault.credential.database.staticrole;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RetryOnAuthFailureDataSourceTest {

    private static final String URL = "jdbc:fakevaultstatic:db";

    private static final FakeDriver DRIVER = new FakeDriver();

    /** The password the "database" accepts. */
    private static final AtomicReference<String> DB_PASSWORD = new AtomicReference<>();

    private static final AtomicReference<String> FAIL_WITH_STATE = new AtomicReference<>();

    private static final AtomicInteger ATTEMPTS = new AtomicInteger();

    private final StaticCredentialRefresher refresher = mock(StaticCredentialRefresher.class);

    private final RetryOnAuthFailureDataSource dataSource = new RetryOnAuthFailureDataSource(URL, null,
            new Properties(), () -> refresher);

    @BeforeAll
    static void register() throws SQLException {
        DriverManager.registerDriver(DRIVER);
    }

    @AfterAll
    static void deregister() throws SQLException {
        DriverManager.deregisterDriver(DRIVER);
    }

    @BeforeEach
    void reset() {
        DB_PASSWORD.set("p1");
        FAIL_WITH_STATE.set(null);
        ATTEMPTS.set(0);
    }

    @Test
    void logsInWithThePasswordHikariHolds() throws SQLException {
        assertThat(dataSource.getConnection("app_user", "p1")).isNotNull();
        assertThat(ATTEMPTS).hasValue(1);
        verify(refresher, never()).refreshAfterAuthFailure(anyString());
    }

    @Test
    void forcedRotationIsRecoveredWithOneRetry() throws SQLException {
        DB_PASSWORD.set("p2");
        when(refresher.refreshAfterAuthFailure("p1"))
            .thenReturn(new StaticCredentials("app_user", "p2", Duration.ofHours(24), Instant.now()));
        assertThat(dataSource.getConnection("app_user", "p1")).isNotNull();
        assertThat(ATTEMPTS).hasValue(2);
    }

    @Test
    void noNewerPasswordMeansTheRefusalIsThrown() {
        DB_PASSWORD.set("p2");
        assertThatExceptionOfType(SQLException.class).isThrownBy(() -> dataSource.getConnection("app_user", "p1"))
            .satisfies(ex -> assertThat(ex.getSQLState()).isEqualTo("28P01"));
        assertThat(ATTEMPTS).hasValue(1);
    }

    @Test
    void otherErrorsAreNotRetried() {
        FAIL_WITH_STATE.set("08001");
        assertThatExceptionOfType(SQLException.class).isThrownBy(() -> dataSource.getConnection("app_user", "p1"));
        verify(refresher, never()).refreshAfterAuthFailure(anyString());
    }

    @Test
    void detectsAuthenticationFailuresInTheCauseChain() {
        SQLException wrapped = new SQLException("pool error", "08000", new SQLException("bad password", "28P01"));
        assertThat(RetryOnAuthFailureDataSource.isAuthenticationFailure(wrapped)).isTrue();
        assertThat(RetryOnAuthFailureDataSource.isAuthenticationFailure(new SQLException("x", "08001"))).isFalse();
    }

    private static final class FakeDriver implements Driver {

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) {
                return null;
            }
            ATTEMPTS.incrementAndGet();
            if (FAIL_WITH_STATE.get() != null) {
                throw new SQLException("connection refused", FAIL_WITH_STATE.get());
            }
            if (!DB_PASSWORD.get().equals(info.getProperty("password"))) {
                throw new SQLException("password authentication failed for user \"app_user\"", "28P01");
            }
            return (Connection) Proxy.newProxyInstance(RetryOnAuthFailureDataSourceTest.class.getClassLoader(),
                    new Class<?>[] { Connection.class }, (proxy, method, args) -> null);
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith("jdbc:fakevaultstatic:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
