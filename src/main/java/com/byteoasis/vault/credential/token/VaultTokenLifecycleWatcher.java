package com.byteoasis.vault.credential.token;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.vault.authentication.AuthenticationEventPublisher;
import org.springframework.vault.authentication.LifecycleAwareSessionManagerSupport;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.authentication.event.AfterLoginEvent;
import org.springframework.vault.authentication.event.AfterLoginTokenRenewedEvent;
import org.springframework.vault.authentication.event.AuthenticationErrorEvent;
import org.springframework.vault.authentication.event.AuthenticationErrorListener;
import org.springframework.vault.authentication.event.AuthenticationEvent;
import org.springframework.vault.authentication.event.AuthenticationListener;
import org.springframework.vault.authentication.event.LoginTokenExpiredEvent;
import org.springframework.vault.authentication.event.LoginTokenRenewalFailedEvent;
import org.springframework.vault.support.LeaseStrategy;
import org.springframework.vault.support.VaultToken;

/**
 * Watches the Vault login token managed by Spring Vault's {@code LifecycleAwareSessionManager}.
 * <ul>
 * <li>Token renewal itself is performed by the session manager
 * ({@code spring.cloud.vault.session.lifecycle.*}); this class logs renewals and failures.</li>
 * <li>Unless turned off, it sets the session manager's lease strategy to {@link LeaseStrategy#retainOnIoError()}:
 * a renewal that fails because Vault could not be reached keeps the token and is tried again at the next
 * scheduled renewal, instead of Spring Vault's default ({@code dropOnError}) of dropping it and logging in
 * again, which needs a login credential that may no longer be valid. Spring Cloud Vault has no property for
 * this.</li>
 * <li>When Spring Vault drops the token, it eagerly re-authenticates (AppRole, Cert, ...): both when a renewal
 * returns a TTL at or below the expiry threshold ({@link LoginTokenExpiredEvent}) and when Vault refuses the
 * renewal, as it does at the max TTL with 500 "past the max TTL, cannot renew" ({@link LoginTokenRenewalFailedEvent}
 * that the lease strategy drops). Spring Vault itself would log in only at the next Vault request.</li>
 * <li>After a re-login produced a <em>different</em> token, all {@link TokenChangeListener}s are notified,
 * which lets the database rotator move its lease to the new token.</li>
 * </ul>
 */
public class VaultTokenLifecycleWatcher implements SmartInitializingSingleton, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(VaultTokenLifecycleWatcher.class);

    private final ObjectProvider<SessionManager> sessionManagerProvider;

    private final ObjectProvider<TokenChangeListener> listenerProvider;

    private final boolean eagerRelogin;

    private final boolean retainTokenOnIoError;

    private final LeaseStrategy leaseStrategy;

    private final AtomicReference<String> currentToken = new AtomicReference<>();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "vault-token-relogin");
        thread.setDaemon(true);
        return thread;
    });

    private volatile SessionManager sessionManager;

    private volatile List<TokenChangeListener> listeners = List.of();

    private final AuthenticationListener authenticationListener = this::onAuthenticationEvent;

    private final AuthenticationErrorListener errorListener = this::onAuthenticationError;

    public VaultTokenLifecycleWatcher(ObjectProvider<SessionManager> sessionManagerProvider,
            ObjectProvider<TokenChangeListener> listenerProvider, boolean eagerRelogin) {
        this(sessionManagerProvider, listenerProvider, eagerRelogin, true);
    }

    public VaultTokenLifecycleWatcher(ObjectProvider<SessionManager> sessionManagerProvider,
            ObjectProvider<TokenChangeListener> listenerProvider, boolean eagerRelogin, boolean retainTokenOnIoError) {
        this.sessionManagerProvider = sessionManagerProvider;
        this.listenerProvider = listenerProvider;
        this.eagerRelogin = eagerRelogin;
        this.retainTokenOnIoError = retainTokenOnIoError;
        this.leaseStrategy = retainTokenOnIoError ? LeaseStrategy.retainOnIoError() : LeaseStrategy.dropOnError();
    }

    @Override
    public void afterSingletonsInstantiated() {
        SessionManager manager = sessionManagerProvider.getIfAvailable();
        if (manager == null) {
            log.warn("No Vault SessionManager bean found; Vault token monitoring is disabled");
            return;
        }
        if (!(manager instanceof AuthenticationEventPublisher eventPublisher)) {
            log.warn("Vault SessionManager {} does not publish authentication events "
                    + "(is spring.cloud.vault.session.lifecycle.enabled=false?). Token monitoring is disabled",
                    manager.getClass().getName());
            return;
        }
        this.sessionManager = manager;
        this.listeners = listenerProvider.orderedStream().toList();

        if (retainTokenOnIoError && manager instanceof LifecycleAwareSessionManagerSupport lifecycleAware) {
            lifecycleAware.setLeaseStrategy(leaseStrategy);
            log.info("Vault token renewal: keeping the token when a renewal fails with a network error");
        }

        try {
            VaultToken token = manager.getSessionToken();
            if (token != null) {
                currentToken.set(token.getToken());
            }
        }
        catch (RuntimeException ex) {
            log.warn("Unable to obtain the initial Vault token: {}", ex.getMessage());
        }

        eventPublisher.addAuthenticationListener(authenticationListener);
        eventPublisher.addErrorListener(errorListener);
        log.info("Vault token lifecycle monitoring active (eager re-login: {}, keep token on network errors: {}, "
                + "{} token change listener(s))", eagerRelogin, retainTokenOnIoError, listeners.size());
    }

    void onAuthenticationEvent(AuthenticationEvent event) {
        if (sessionManager == null) {
            return;
        }
        if (event instanceof AfterLoginEvent) {
            handleLogin((VaultToken) event.getSource());
        }
        else if (event instanceof AfterLoginTokenRenewedEvent) {
            log.debug("Vault token renewed");
        }
        else if (event instanceof LoginTokenExpiredEvent) {
            log.info("Vault token can no longer be renewed (max TTL reached)"
                    + (eagerRelogin ? "; re-authenticating now" : "; re-login deferred to next Vault request"));
            if (eagerRelogin) {
                executor.execute(this::relogin);
            }
        }
    }

    void onAuthenticationError(AuthenticationErrorEvent event) {
        if (sessionManager == null) {
            return;
        }
        if (event instanceof LoginTokenRenewalFailedEvent) {
            if (!leaseStrategy.shouldDrop(event.getException())) {
                log.warn("Vault token renewal failed with a network error; keeping the token and trying again at "
                        + "the next scheduled renewal: {}", event.getException().getMessage());
                return;
            }
            // Spring Vault has dropped the token (e.g. 500 "past the max TTL, cannot renew" at the cap, or a
            // revoked token) and schedules nothing more: without this, the next login waits for the next Vault call.
            log.warn("Vault token renewal refused; the token was dropped"
                    + (eagerRelogin ? ", re-authenticating now: {}" : ", re-login deferred to next Vault request: {}"),
                    event.getException().getMessage());
            if (eagerRelogin) {
                executor.execute(this::relogin);
            }
            return;
        }
        log.error("Vault authentication error ({})", event.getClass().getSimpleName(), event.getException());
    }

    private void relogin() {
        SessionManager manager = this.sessionManager;
        if (manager == null) {
            return;
        }
        try {
            manager.getSessionToken();
        }
        catch (RuntimeException ex) {
            log.error("Vault re-login failed; database leases owned by the old token will be revoked when it expires",
                    ex);
        }
    }

    private void handleLogin(VaultToken token) {
        if (token == null) {
            return;
        }
        String newToken = token.getToken();
        String previous = currentToken.getAndSet(newToken);
        if (previous == null || previous.equals(newToken)) {
            return;
        }
        log.info("Vault re-login completed with a new token; notifying {} listener(s)", listeners.size());
        for (TokenChangeListener listener : listeners) {
            try {
                listener.onTokenChanged(token);
            }
            catch (RuntimeException ex) {
                log.error("TokenChangeListener {} failed", listener.getClass().getName(), ex);
            }
        }
    }

    @Override
    public void destroy() {
        // the session manager is destroyed together with the context; just stop reacting to its events
        this.sessionManager = null;
        executor.shutdownNow();
    }
}
