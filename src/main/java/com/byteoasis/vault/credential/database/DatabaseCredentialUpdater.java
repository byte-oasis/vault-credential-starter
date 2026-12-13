package com.byteoasis.vault.credential.database;

/**
 * Applies new database credentials to the running application (typically a connection pool).
 * <p>
 * Register your own bean to support multiple data sources or non-Hikari pools.
 */
@FunctionalInterface
public interface DatabaseCredentialUpdater {

    void update(String username, String password);
}
