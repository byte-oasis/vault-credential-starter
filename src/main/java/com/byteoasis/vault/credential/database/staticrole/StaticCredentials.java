package com.byteoasis.vault.credential.database.staticrole;

import java.time.Duration;
import java.time.Instant;

/**
 * Credentials read from a Vault static role. Never prints the password.
 *
 * @param username the database user (the same for the whole life of the role)
 * @param password its current password
 * @param ttl time until Vault's next scheduled rotation, as reported with the read
 * @param readAt when the starter read them
 */
public record StaticCredentials(String username, String password, Duration ttl, Instant readAt) {

    boolean sameSecretAs(StaticCredentials other) {
        return other != null && username.equals(other.username) && password.equals(other.password);
    }

    @Override
    public String toString() {
        return "StaticCredentials[username=" + username + ", password=******, ttl=" + ttl + ", readAt=" + readAt + "]";
    }
}
