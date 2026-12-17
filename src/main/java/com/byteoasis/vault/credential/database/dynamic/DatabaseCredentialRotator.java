package com.byteoasis.vault.credential.database.dynamic;

import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.Lease;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.lease.event.AfterSecretLeaseRenewedEvent;
import org.springframework.vault.core.lease.event.LeaseErrorListener;
import org.springframework.vault.core.lease.event.LeaseListener;
import org.springframework.vault.core.lease.event.SecretLeaseCreatedEvent;
import org.springframework.vault.core.lease.event.SecretLeaseEvent;
import org.springframework.vault.core.lease.event.SecretLeaseExpiredEvent;
import org.springframework.vault.support.VaultToken;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.token.TokenChangeListener;
import com.byteoasis.vault.credential.database.DatabaseCredentialUpdater;
import com.byteoasis.vault.credential.database.DatabaseCredentialsRotatedEvent;

/**
 * Keeps dynamic database credentials valid for the lifetime of the application.
 * <p>
 * Spring Cloud Vault fetches the credentials at startup and registers them in the
 * {@link SecretLeaseContainer} in {@code RENEW} mode: the lease is renewed until it reaches its
 * {@code max_ttl}, after which nothing happens and the database user is eventually dropped. This class:
 * <ol>
 * <li>renewal of the active lease is left to the container
 * ({@code spring.cloud.vault.config.lifecycle.*}),</li>
 * <li>on expiry of the startup lease, switches to a {@code ROTATE}-mode secret on the same path, which the
 * container keeps rotating automatically from then on,</li>
 * <li>after a Vault token re-login, rotates on demand so the lease is owned by the new token,</li>
 * <li>applies every new username/password through the {@link DatabaseCredentialUpdater} (HikariCP by
 * default) and publishes a {@link DatabaseCredentialsRotatedEvent}.</li>
 * </ol>
 */
public class DatabaseCredentialRotator implements SmartInitializingSingleton, DisposableBean, TokenChangeListener {

    private static final Logger log = LoggerFactory.getLogger(DatabaseCredentialRotator.class);

    private final ObjectProvider<SecretLeaseContainer> containerProvider;

    private final DatabaseCredentialUpdater updater;

    private final ApplicationEventPublisher eventPublisher;

    private final VaultCredentialProperties.Database properties;

    private final String path;

    private final Object monitor = new Object();

    private final LeaseListener leaseListener = this::onLeaseEvent;

    private final LeaseErrorListener errorListener = this::onLeaseError;

    private volatile SecretLeaseContainer container;

    private volatile RequestedSecret rotatingSecret;

    private volatile String currentUsername;

    private volatile String pendingReason;

    public DatabaseCredentialRotator(ObjectProvider<SecretLeaseContainer> containerProvider,
            DatabaseCredentialUpdater updater, ApplicationEventPublisher eventPublisher,
            VaultCredentialProperties.Database properties, String path) {
        this.containerProvider = containerProvider;
        this.updater = updater;
        this.eventPublisher = eventPublisher;
        this.properties = properties;
        this.path = path;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (path == null || path.isBlank()) {
            log.warn("No Vault database credential path configured (set spring.cloud.vault.database.role "
                    + "or vault.credential.database.path); database credential rotation is disabled");
            return;
        }
        SecretLeaseContainer leaseContainer = containerProvider.getIfAvailable();
        if (leaseContainer == null) {
            log.warn("No SecretLeaseContainer bean found (is spring.cloud.vault.config.lifecycle.enabled=false?); "
                    + "database credential rotation is disabled");
            return;
        }
        this.container = leaseContainer;
        leaseContainer.addLeaseListener(leaseListener);
        leaseContainer.addErrorListener(errorListener);
        log.info("Vault database credential rotation active for '{}'", path);
    }

    /**
     * Requests new credentials now.
     * @param reason free text used in logs and the published event
     */
    public void rotateNow(String reason) {
        SecretLeaseContainer leaseContainer = this.container;
        if (leaseContainer == null) {
            return;
        }
        synchronized (monitor) {
            pendingReason = reason;
            RequestedSecret secret = rotatingSecret;
            log.info("Requesting new database credentials for '{}' ({})", path, reason);
            if (secret == null) {
                // assign before registering: the container fetches synchronously and fires the
                // created event on this thread
                secret = RequestedSecret.rotating(path);
                rotatingSecret = secret;
                leaseContainer.addRequestedSecret(secret);
            }
            else {
                leaseContainer.rotate(secret);
            }
        }
    }

    @Override
    public void onTokenChanged(VaultToken newToken) {
        if (properties.isRotateOnTokenChange()) {
            rotateNow("Vault token re-login");
        }
    }

    void onLeaseEvent(SecretLeaseEvent event) {
        if (container == null) {
            return;
        }
        RequestedSecret source = (RequestedSecret) event.getSource();
        if (source == null || !path.equals(source.getPath())) {
            return;
        }

        if (source == rotatingSecret) {
            if (event instanceof SecretLeaseCreatedEvent created) {
                apply(created);
            }
            else if (event instanceof AfterSecretLeaseRenewedEvent) {
                log.debug("Database lease for '{}' renewed: {}", path, describe(event.getLease()));
            }
            return;
        }

        // Lease registered by Spring Cloud Vault at startup (RENEW mode)
        if (event instanceof SecretLeaseCreatedEvent created && rotatingSecret == null) {
            Object username = created.getSecrets().get(properties.getUsernameKey());
            if (username != null) {
                currentUsername = username.toString();
            }
        }
        else if (event instanceof AfterSecretLeaseRenewedEvent && rotatingSecret == null) {
            log.debug("Database lease for '{}' renewed: {}", path, describe(event.getLease()));
        }
        else if (event instanceof SecretLeaseExpiredEvent && source.getMode() == RequestedSecret.Mode.RENEW
                && rotatingSecret == null && properties.isRotateOnLeaseExpiry()) {
            rotateNow("startup lease reached max TTL");
        }
    }

    void onLeaseError(SecretLeaseEvent event, Exception exception) {
        if (container == null) {
            return;
        }
        RequestedSecret source = (RequestedSecret) event.getSource();
        if (source == null || !path.equals(source.getPath())) {
            return;
        }
        if (rotatingSecret != null && source != rotatingSecret) {
            // the superseded startup lease; failures are expected once it was replaced
            log.debug("Ignoring error of superseded database lease for '{}': {}", path, exception.getMessage());
            return;
        }
        log.error("Vault database lease error for '{}'", path, exception);
    }

    private void apply(SecretLeaseCreatedEvent event) {
        Map<String, Object> secrets = event.getSecrets();
        Object username = secrets.get(properties.getUsernameKey());
        Object password = secrets.get(properties.getPasswordKey());
        if (username == null || password == null) {
            log.error("Vault response for '{}' has no '{}'/'{}' keys; credentials not applied", path,
                    properties.getUsernameKey(), properties.getPasswordKey());
            return;
        }
        String reason = pendingReason != null ? pendingReason : "lease max TTL reached";
        pendingReason = null;

        try {
            updater.update(username.toString(), password.toString());
        }
        catch (RuntimeException ex) {
            log.error("Failed to apply rotated database credentials for '{}'", path, ex);
            return;
        }

        String previous = currentUsername;
        currentUsername = username.toString();
        Lease lease = event.getLease();
        log.info("Database credentials for '{}' rotated ({}): {} -> {} [{}]", path, reason, previous,
                currentUsername, describe(lease));

        eventPublisher.publishEvent(new DatabaseCredentialsRotatedEvent(this, path, previous, currentUsername,
                lease != null ? lease.getLeaseId() : null, lease != null ? lease.getLeaseDuration() : null,
                reason));
    }

    /** Username currently used by the pool, if known. */
    public String getCurrentUsername() {
        return currentUsername;
    }

    public String getPath() {
        return path;
    }

    private static String describe(Lease lease) {
        if (lease == null) {
            return "no lease";
        }
        Duration ttl = lease.getLeaseDuration();
        return "lease ttl=" + ttl + ", renewable=" + lease.isRenewable();
    }

    @Override
    public void destroy() {
        // the container is destroyed together with the context; just stop reacting to its events
        this.container = null;
    }
}
