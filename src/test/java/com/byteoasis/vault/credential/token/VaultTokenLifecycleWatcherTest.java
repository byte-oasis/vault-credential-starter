package com.byteoasis.vault.credential.token;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.vault.authentication.LifecycleAwareSessionManager;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.authentication.event.AfterLoginEvent;
import org.springframework.vault.authentication.event.AuthenticationErrorListener;
import org.springframework.vault.authentication.event.AuthenticationListener;
import org.springframework.vault.authentication.event.LoginTokenExpiredEvent;
import org.springframework.vault.authentication.event.LoginTokenRenewalFailedEvent;
import org.springframework.vault.VaultException;
import org.springframework.vault.support.LeaseStrategy;
import org.springframework.vault.support.VaultToken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VaultTokenLifecycleWatcherTest {

    private final LifecycleAwareSessionManager sessionManager = mock(LifecycleAwareSessionManager.class);

    private final List<String> changes = new ArrayList<>();

    private VaultTokenLifecycleWatcher watcher;

    private AuthenticationListener listener;

    private AuthenticationErrorListener errorListener;

    @BeforeEach
    void setUp() {
        when(sessionManager.getSessionToken()).thenReturn(VaultToken.of("t1"));

        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.registerSingleton("sessionManager", sessionManager);
        beanFactory.registerSingleton("tokenListener", (TokenChangeListener) token -> changes.add(token.getToken()));

        watcher = new VaultTokenLifecycleWatcher(beanFactory.getBeanProvider(SessionManager.class),
                beanFactory.getBeanProvider(TokenChangeListener.class), true, true);
        watcher.afterSingletonsInstantiated();

        ArgumentCaptor<AuthenticationListener> captor = ArgumentCaptor.forClass(AuthenticationListener.class);
        verify(sessionManager).addAuthenticationListener(captor.capture());
        listener = captor.getValue();

        ArgumentCaptor<AuthenticationErrorListener> errors = ArgumentCaptor.forClass(AuthenticationErrorListener.class);
        verify(sessionManager).addErrorListener(errors.capture());
        errorListener = errors.getValue();
    }

    @AfterEach
    void tearDown() {
        watcher.destroy();
    }

    @Test
    void sameTokenLoginDoesNotNotify() {
        listener.onAuthenticationEvent(new AfterLoginEvent(VaultToken.of("t1")));
        assertThat(changes).isEmpty();
    }

    @Test
    void newTokenLoginNotifiesListenersOnce() {
        listener.onAuthenticationEvent(new AfterLoginEvent(VaultToken.of("t2")));
        listener.onAuthenticationEvent(new AfterLoginEvent(VaultToken.of("t2")));
        assertThat(changes).containsExactly("t2");
    }

    @Test
    void expiredTokenTriggersEagerRelogin() {
        listener.onAuthenticationEvent(new LoginTokenExpiredEvent(VaultToken.of("t1")));
        // once during startup, once for the eager re-login
        verify(sessionManager, timeout(2000).times(2)).getSessionToken();
    }

    @Test
    void keepsTheTokenOnNetworkErrorsAndDropsItOnRefusals() {
        ArgumentCaptor<LeaseStrategy> strategy = ArgumentCaptor.forClass(LeaseStrategy.class);
        verify(sessionManager).setLeaseStrategy(strategy.capture());
        assertThat(strategy.getValue().shouldDrop(new VaultException("Cannot renew token",
                new IOException("wrapped", new SocketTimeoutException("Read timed out"))))).isFalse();
        assertThat(strategy.getValue().shouldDrop(new VaultException("Status 403 Forbidden"))).isTrue();
    }

    @Test
    void springDefaultIsKeptWhenTurnedOff() {
        LifecycleAwareSessionManager other = mock(LifecycleAwareSessionManager.class);
        when(other.getSessionToken()).thenReturn(VaultToken.of("t1"));
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.registerSingleton("sessionManager", other);
        VaultTokenLifecycleWatcher off = new VaultTokenLifecycleWatcher(beanFactory.getBeanProvider(SessionManager.class),
                beanFactory.getBeanProvider(TokenChangeListener.class), true, false);
        off.afterSingletonsInstantiated();
        verify(other, never()).setLeaseStrategy(any(LeaseStrategy.class));
        off.destroy();
    }

    @Test
    void eventsIgnoredAfterDestroy() {
        watcher.destroy();
        listener.onAuthenticationEvent(new AfterLoginEvent(VaultToken.of("t9")));
        assertThat(changes).isEmpty();
        verify(sessionManager, times(1)).getSessionToken();
    }

    @Test
    void refusedRenewalAtMaxTtlTriggersEagerRelogin() {
        errorListener.onAuthenticationError(new LoginTokenRenewalFailedEvent(VaultToken.of("t1"),
                new VaultException("Cannot renew token: Status 500 Internal Server Error past the max TTL, cannot renew")));
        // once during startup, once for the eager re-login
        verify(sessionManager, timeout(2000).times(2)).getSessionToken();
    }

    @Test
    void renewalFailingOnNetworkErrorDoesNotRelogin() throws InterruptedException {
        errorListener.onAuthenticationError(new LoginTokenRenewalFailedEvent(VaultToken.of("t1"),
                new VaultException("Cannot renew token", new IOException("wrapped", new SocketTimeoutException("Read timed out")))));
        Thread.sleep(300);
        verify(sessionManager, times(1)).getSessionToken();
    }

    @Test
    void refusedRenewalWithoutEagerReloginWaitsForNextRequest() throws InterruptedException {
        LifecycleAwareSessionManager other = mock(LifecycleAwareSessionManager.class);
        when(other.getSessionToken()).thenReturn(VaultToken.of("t1"));
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.registerSingleton("sessionManager", other);
        VaultTokenLifecycleWatcher lazy = new VaultTokenLifecycleWatcher(beanFactory.getBeanProvider(SessionManager.class),
                beanFactory.getBeanProvider(TokenChangeListener.class), false, true);
        lazy.afterSingletonsInstantiated();
        ArgumentCaptor<AuthenticationErrorListener> errors = ArgumentCaptor.forClass(AuthenticationErrorListener.class);
        verify(other).addErrorListener(errors.capture());
        errors.getValue().onAuthenticationError(new LoginTokenRenewalFailedEvent(VaultToken.of("t1"),
                new VaultException("Status 500 past the max TTL, cannot renew")));
        Thread.sleep(300);
        verify(other, times(1)).getSessionToken();
        lazy.destroy();
    }
}
