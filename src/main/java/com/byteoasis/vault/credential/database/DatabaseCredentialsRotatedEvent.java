package com.byteoasis.vault.credential.database;

import java.time.Duration;

import org.springframework.context.ApplicationEvent;

/**
 * Published after new dynamic database credentials were applied. Never carries the password.
 */
public class DatabaseCredentialsRotatedEvent extends ApplicationEvent {

    private final String path;

    private final String previousUsername;

    private final String username;

    private final String leaseId;

    private final Duration leaseDuration;

    private final String reason;

    public DatabaseCredentialsRotatedEvent(Object source, String path, String previousUsername, String username,
            String leaseId, Duration leaseDuration, String reason) {
        super(source);
        this.path = path;
        this.previousUsername = previousUsername;
        this.username = username;
        this.leaseId = leaseId;
        this.leaseDuration = leaseDuration;
        this.reason = reason;
    }

    public String getPath() {
        return path;
    }

    public String getPreviousUsername() {
        return previousUsername;
    }

    public String getUsername() {
        return username;
    }

    public String getLeaseId() {
        return leaseId;
    }

    public Duration getLeaseDuration() {
        return leaseDuration;
    }

    public String getReason() {
        return reason;
    }
}
