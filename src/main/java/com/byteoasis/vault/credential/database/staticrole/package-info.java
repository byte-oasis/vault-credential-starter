/**
 * Static role: one existing database user whose password Vault rotates. {@link com.byteoasis.vault.credential.database.staticrole.StaticCredentialRefresher} re-reads {@code static-creds/<role>} after each rotation; {@link com.byteoasis.vault.credential.database.staticrole.RetryOnAuthFailureDataSource} re-reads and retries once when a login is refused.
 */
package com.byteoasis.vault.credential.database.staticrole;
