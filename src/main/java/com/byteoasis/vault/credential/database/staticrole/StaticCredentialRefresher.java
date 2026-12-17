package com.byteoasis.vault.credential.database.staticrole;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.database.DatabaseCredentialUpdater;
import com.byteoasis.vault.credential.database.DatabaseCredentialsRotatedEvent;

/**
 * Keeps the password of a Vault <b>static role</b> current in the connection pool.
 * <p>
 * Vault changes the password of one existing database user every {@code rotation_period} and tells nobody. The
 * answer from {@code static-creds/<role>} has no lease, so Spring Vault's lease container never re-reads it; it only
 * says how long until the next change ({@code ttl}). This class:
 * <ol>
 * <li>reads the role again {@code ttl + read-after-rotation} after each read (at least every
 * {@code max-check-interval}, so forced rotations are found even without a refused login),</li>
 * <li>applies a changed password through the {@link DatabaseCredentialUpdater} (HikariCP by default) and publishes a
 * {@link DatabaseCredentialsRotatedEvent},</li>
 * <li>on request from {@link RetryOnAuthFailureDataSource}, re-reads at once after the database refused the password
 * (at most every {@code min-reread-interval}),</li>
 * <li>keeps the current password and retries every {@code retry-interval} while Vault can't be read.</li>
 * </ol>
 */
public class StaticCredentialRefresher implements SmartInitializingSingleton, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(StaticCredentialRefresher.class);

    private final ObjectProvider<VaultOperations> vaultProvider;

    private final DatabaseCredentialUpdater updater;

    private final ApplicationEventPublisher eventPublisher;

    private final VaultCredentialProperties.Database properties;

    private final VaultCredentialProperties.StaticRole settings;

    private final String path;

    private final Clock clock;

    private volatile StaticCredentials current;

    /** Reads in a row that found the rotation due ({@code ttl} 0) but the password not yet changed. */
    private volatile int overdueReads;

    private ScheduledExecutorService executor;

    private ScheduledFuture<?> pending;

    public StaticCredentialRefresher(ObjectProvider<VaultOperations> vaultProvider, DatabaseCredentialUpdater updater,
            ApplicationEventPublisher eventPublisher, VaultCredentialProperties.Database properties, String path,
            Clock clock) {
        this.vaultProvider = vaultProvider;
        this.updater = updater;
        this.eventPublisher = eventPublisher;
        this.properties = properties;
        this.settings = properties.getStaticRole();
        this.path = path;
        this.clock = clock;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (path == null || path.isBlank()) {
            log.warn("No Vault static role configured (set spring.cloud.vault.database.role "
                    + "or vault.credential.database.path); static credential refresh is disabled");
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "vault-static-credentials");
            thread.setDaemon(true);
            return thread;
        });
        log.info("Vault static role refresh active for '{}'", path);
        schedule(readAndPlan("startup"));
    }

    /** Re-reads the static role now and reschedules. For example from an admin endpoint. */
    public void refreshNow(String reason) {
        schedule(readAndPlan(reason));
    }

    /**
     * Called when the database refused {@code usedPassword}. Re-reads Vault unless that was done less than
     * {@code min-reread-interval} ago.
     * @return credentials with a different password, already applied to the pool, or {@code null} if there are none
     */
    public StaticCredentials refreshAfterAuthFailure(String usedPassword) {
        StaticCredentials newer = null;
        synchronized (this) {
            StaticCredentials c = current;
            if (c != null && usedPassword != null && !c.password().equals(usedPassword)) {
                return c; // another thread or the schedule already picked up the new password
            }
            if (c != null && Duration.between(c.readAt(), clock.instant()).compareTo(settings.getMinRereadInterval()) < 0) {
                log.debug("Not re-reading '{}': last read less than {} ago", path, settings.getMinRereadInterval());
                return null;
            }
            try {
                read("database refused the password");
            }
            catch (RuntimeException ex) {
                log.warn("Could not re-read '{}' after a refused login: {}", path, ex.getMessage());
                return null;
            }
            StaticCredentials fresh = current;
            if (usedPassword == null || !fresh.password().equals(usedPassword)) {
                newer = fresh;
            }
        }
        schedule(delayAfter(current));
        return newer;
    }

    /** The credentials read last, or {@code null} before the first read. */
    public StaticCredentials getCurrent() {
        return current;
    }

    public String getPath() {
        return path;
    }

    /** Reads, applies a change, and returns when to read next. Package-private for tests. */
    Duration readAndPlan(String reason) {
        try {
            read(reason);
            return delayAfter(current);
        }
        catch (RuntimeException ex) {
            StaticCredentials c = current;
            log.warn("Could not read Vault static role '{}'; keeping {} and trying again in {}: {}", path,
                    (c == null) ? "the startup password" : "the current password", settings.getRetryInterval(),
                    ex.getMessage());
            return settings.getRetryInterval();
        }
    }

    Duration delayAfter(StaticCredentials credentials) {
        Duration max = settings.getMaxCheckInterval();
        if (credentials == null || credentials.ttl() == null) {
            return max;
        }
        Duration next;
        if (credentials.ttl().isZero()) {
            // Vault rotates a few seconds after ttl reaches 0; look again soon, backing off if it stays overdue
            next = settings.getReadAfterRotation().multipliedBy(1L << Math.min(overdueReads, 16));
        }
        else {
            next = credentials.ttl().plus(settings.getReadAfterRotation());
        }
        return next.compareTo(max) < 0 ? next : max;
    }

    private synchronized void read(String reason) {
        VaultOperations vault = vaultProvider.getObject();
        VaultResponse response = vault.read(path);
        if (response == null || response.getData() == null) {
            throw new IllegalStateException("Vault returned nothing for " + path);
        }
        Map<String, Object> data = response.getData();
        Object username = data.get(properties.getUsernameKey());
        Object password = data.get(properties.getPasswordKey());
        if (username == null || password == null) {
            throw new IllegalStateException("Vault response for " + path + " has no '" + properties.getUsernameKey()
                    + "'/'" + properties.getPasswordKey() + "' keys");
        }
        StaticCredentials fresh = new StaticCredentials(username.toString(), password.toString(),
                seconds(data.get("ttl")), clock.instant());
        StaticCredentials previous = current;
        current = fresh;
        boolean overdue = fresh.ttl() != null && fresh.ttl().isZero();
        overdueReads = (overdue && fresh.sameSecretAs(previous)) ? overdueReads + 1 : 0;
        if (previous == null) {
            // Spring Cloud Vault configured the pool from the same role at startup; this makes sure it matches.
            updater.update(fresh.username(), fresh.password());
            log.info("Read static role '{}' (user {}); next read in {}", path, fresh.username(), delayAfter(fresh));
            return;
        }
        if (fresh.sameSecretAs(previous)) {
            log.debug("Static role '{}' unchanged; next read in {}", path, delayAfter(fresh));
            return;
        }
        updater.update(fresh.username(), fresh.password());
        log.info("Database password for '{}' rotated ({}): user {} now uses the new password", path, reason,
                fresh.username());
        eventPublisher.publishEvent(new DatabaseCredentialsRotatedEvent(this, path, previous.username(),
                fresh.username(), null, fresh.ttl(), reason));
    }

    private synchronized void schedule(Duration delay) {
        if (executor == null || executor.isShutdown()) {
            return;
        }
        if (pending != null) {
            pending.cancel(false);
        }
        pending = executor.schedule(() -> schedule(readAndPlan("scheduled read after rotation")),
                Math.max(0, delay.toMillis()), TimeUnit.MILLISECONDS);
    }

    private static Duration seconds(Object value) {
        if (value instanceof Number number) {
            return Duration.ofSeconds(number.longValue());
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Duration.ofSeconds(Long.parseLong(text.trim()));
            }
            catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    @Override
    public void destroy() {
        ScheduledExecutorService e = executor;
        if (e != null) {
            e.shutdownNow();
        }
    }
}
