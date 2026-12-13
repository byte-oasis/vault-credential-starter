package com.byteoasis.vault.credential;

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
 *     database:
 *       enabled: true
 *       path: database/creds/my-app-rw   # defaults to ${spring.cloud.vault.database.backend}/creds/${spring.cloud.vault.database.role}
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

        /** Rotate dynamic database credentials into the connection pool. */
        private boolean enabled = true;

        /**
         * Vault path of the dynamic credentials, e.g. {@code database/creds/my-app-rw}. Defaults to
         * {@code ${spring.cloud.vault.database.backend:database}/creds/${spring.cloud.vault.database.role}}.
         */
        private String path;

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
}
