package com.byteoasis.vault.credential;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the Vault credential starter.
 *
 * <pre>
 * vault:
 *   credential:
 *     enabled: true
 *     token:
 *       eager-relogin: true
 *       retain-on-io-error: true
 *     database:
 *       enabled: true
 *       path: database/creds/my-app-rw   # defaults to ${spring.cloud.vault.database.backend}/creds/${spring.cloud.vault.database.role}
 *                                        # (static-creds/ when spring.cloud.vault.database.static-role=true)
 *       static-role:                     # only used for static roles
 *         read-after-rotation: 2s
 *         max-check-interval: 5m
 * </pre>
 */
@ConfigurationProperties(prefix = "vault.credential")
public class VaultCredentialProperties {

    /** Master switch for the starter. */
    private boolean enabled = true;

    private final Token token = new Token();

    private final Database database = new Database();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Token getToken() {
        return token;
    }

    public Database getDatabase() {
        return database;
    }

    public static class Token {

        /** Monitor the Vault login token (renewal, expiry, re-login). */
        private boolean enabled = true;

        /**
         * Re-authenticate immediately when the token can no longer be renewed (max TTL reached) instead
         * of waiting for the next Vault request.
         */
        private boolean eagerRelogin = true;

        /**
         * Keep the token when a renewal fails because Vault could not be reached, and try again at the next
         * scheduled renewal, instead of Spring Vault's default of dropping it and logging in again.
         */
        private boolean retainOnIoError = true;

        public boolean isRetainOnIoError() {
            return retainOnIoError;
        }

        public void setRetainOnIoError(boolean retainOnIoError) {
            this.retainOnIoError = retainOnIoError;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isEagerRelogin() {
            return eagerRelogin;
        }

        public void setEagerRelogin(boolean eagerRelogin) {
            this.eagerRelogin = eagerRelogin;
        }
    }

    public static class Database {

        /** Keep database credentials (dynamic or static role) current in the connection pool. */
        private boolean enabled = true;

        /**
         * Vault path of the credentials, e.g. {@code database/creds/my-app-rw} (dynamic role) or
         * {@code database/static-creds/my-app} (static role). Defaults to
         * {@code ${spring.cloud.vault.database.backend:database}/creds/${spring.cloud.vault.database.role}}, or
         * {@code .../static-creds/...} when {@code spring.cloud.vault.database.static-role=true}. A path containing
         * {@code /static-creds/} is treated as a static role.
         */
        private String path;

        /** Settings for static roles. */
        private final StaticRole staticRole = new StaticRole();

        /** Key of the username in the Vault response. */
        private String usernameKey = "username";

        /** Key of the password in the Vault response. */
        private String passwordKey = "password";

        /**
         * Request new credentials when the startup lease reaches its max TTL and can no longer be renewed.
         */
        private boolean rotateOnLeaseExpiry = true;

        /**
         * Request new credentials after the Vault token was replaced by a re-login. Leases are owned by the
         * token that created them; when the old token expires Vault revokes them (and drops the DB user).
         */
        private boolean rotateOnTokenChange = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public StaticRole getStaticRole() {
            return staticRole;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getUsernameKey() {
            return usernameKey;
        }

        public void setUsernameKey(String usernameKey) {
            this.usernameKey = usernameKey;
        }

        public String getPasswordKey() {
            return passwordKey;
        }

        public void setPasswordKey(String passwordKey) {
            this.passwordKey = passwordKey;
        }

        public boolean isRotateOnLeaseExpiry() {
            return rotateOnLeaseExpiry;
        }

        public void setRotateOnLeaseExpiry(boolean rotateOnLeaseExpiry) {
            this.rotateOnLeaseExpiry = rotateOnLeaseExpiry;
        }

        public boolean isRotateOnTokenChange() {
            return rotateOnTokenChange;
        }

        public void setRotateOnTokenChange(boolean rotateOnTokenChange) {
            this.rotateOnTokenChange = rotateOnTokenChange;
        }
    }

    /**
     * Static roles: Vault changes the password of one existing database user every {@code rotation_period}. The
     * answer has no lease, only {@code ttl} (time to the next rotation), so the starter re-reads it on its own timer.
     */
    public static class StaticRole {

        /** Re-read this long after the expected rotation ({@code ttl}). */
        private Duration readAfterRotation = Duration.ofSeconds(2);

        /** Re-read at least this often, so a forced rotation is picked up even without a refused login. */
        private Duration maxCheckInterval = Duration.ofMinutes(5);

        /** Wait before trying again when Vault can't be read. */
        private Duration retryInterval = Duration.ofSeconds(30);

        /** After the database refuses the password, re-read Vault at most this often. */
        private Duration minRereadInterval = Duration.ofSeconds(10);

        /**
         * When the database refuses the password (SQLState class 28, e.g. a forced rotation), re-read Vault and retry
         * that connection once. Works by giving the Hikari pool a small DataSource wrapper.
         */
        private boolean retryOnAuthFailure = true;

        public Duration getReadAfterRotation() {
            return readAfterRotation;
        }

        public void setReadAfterRotation(Duration readAfterRotation) {
            this.readAfterRotation = readAfterRotation;
        }

        public Duration getMaxCheckInterval() {
            return maxCheckInterval;
        }

        public void setMaxCheckInterval(Duration maxCheckInterval) {
            this.maxCheckInterval = maxCheckInterval;
        }

        public Duration getRetryInterval() {
            return retryInterval;
        }

        public void setRetryInterval(Duration retryInterval) {
            this.retryInterval = retryInterval;
        }

        public Duration getMinRereadInterval() {
            return minRereadInterval;
        }

        public void setMinRereadInterval(Duration minRereadInterval) {
            this.minRereadInterval = minRereadInterval;
        }

        public boolean isRetryOnAuthFailure() {
            return retryOnAuthFailure;
        }

        public void setRetryOnAuthFailure(boolean retryOnAuthFailure) {
            this.retryOnAuthFailure = retryOnAuthFailure;
        }
    }
}
