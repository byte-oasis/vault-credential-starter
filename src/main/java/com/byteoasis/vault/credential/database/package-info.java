/**
 * Shared by both database modes: applying new credentials to the pool ({@link com.byteoasis.vault.credential.database.DatabaseCredentialUpdater}, HikariCP by default) and the {@link com.byteoasis.vault.credential.database.DatabaseCredentialsRotatedEvent}. Mode-specific code lives in {@code staticrole} and {@code dynamic}.
 */
package com.byteoasis.vault.credential.database;
