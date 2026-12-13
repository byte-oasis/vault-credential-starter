package com.byteoasis.vault.credential.database;

import java.sql.SQLException;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;

/**
 * Swaps credentials on the application's (primary) {@link HikariDataSource} at runtime and soft-evicts
 * existing connections. Idle connections are closed immediately; in-use connections are closed when
 * returned to the pool, so in-flight transactions complete normally.
 */
public class HikariCredentialUpdater implements DatabaseCredentialUpdater {

    private static final Logger log = LoggerFactory.getLogger(HikariCredentialUpdater.class);

    private final ObjectProvider<DataSource> dataSourceProvider;

    public HikariCredentialUpdater(ObjectProvider<DataSource> dataSourceProvider) {
        this.dataSourceProvider = dataSourceProvider;
    }

    @Override
    public synchronized void update(String username, String password) {
        HikariDataSource hikari = unwrap(dataSourceProvider.getIfAvailable());
        if (hikari == null) {
            log.warn("No HikariDataSource found; rotated database credentials were not applied. "
                    + "Register a custom DatabaseCredentialUpdater bean.");
            return;
        }
        HikariConfigMXBean config = hikari.getHikariConfigMXBean();
        config.setUsername(username);
        config.setPassword(password);

        HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
        if (pool != null) {
            pool.softEvictConnections();
        }
        log.debug("HikariCP pool '{}' now uses database user '{}'", hikari.getPoolName(), username);
    }

    private static HikariDataSource unwrap(DataSource dataSource) {
        if (dataSource == null) {
            return null;
        }
        if (dataSource instanceof HikariDataSource hikari) {
            return hikari;
        }
        try {
            if (dataSource.isWrapperFor(HikariDataSource.class)) {
                return dataSource.unwrap(HikariDataSource.class);
            }
        }
        catch (SQLException ex) {
            log.debug("Unable to unwrap DataSource {}", dataSource.getClass().getName(), ex);
        }
        return null;
    }
}
