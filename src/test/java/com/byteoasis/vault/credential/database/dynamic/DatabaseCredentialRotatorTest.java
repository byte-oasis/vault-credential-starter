package com.byteoasis.vault.credential.database.dynamic;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.Lease;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.lease.event.LeaseListener;
import org.springframework.vault.core.lease.event.SecretLeaseCreatedEvent;
import org.springframework.vault.core.lease.event.SecretLeaseExpiredEvent;
import org.springframework.vault.support.VaultToken;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.database.DatabaseCredentialsRotatedEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class DatabaseCredentialRotatorTest {

    private static final String PATH = "database/creds/my-app-rw";

    private final SecretLeaseContainer container = mock(SecretLeaseContainer.class);

    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);

    private final List<String> applied = new ArrayList<>();

    private DatabaseCredentialRotator rotator;

    private LeaseListener listener;

    @BeforeEach
    void setUp() {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.registerSingleton("container", container);

        rotator = new DatabaseCredentialRotator(beanFactory.getBeanProvider(SecretLeaseContainer.class),
                (username, password) -> applied.add(username + ":" + password), publisher,
                new VaultCredentialProperties().getDatabase(), PATH);
        rotator.afterSingletonsInstantiated();

        ArgumentCaptor<LeaseListener> captor = ArgumentCaptor.forClass(LeaseListener.class);
        verify(container).addLeaseListener(captor.capture());
        listener = captor.getValue();

        // simulate the container fetching synchronously when a secret is registered
        doAnswer(invocation -> {
            RequestedSecret secret = invocation.getArgument(0);
            listener.onLeaseEvent(created(secret, "v-user-2", "pw-2"));
            return null;
        }).when(container).addRequestedSecret(any(RequestedSecret.class));
    }

    @Test
    void startupLeaseExpiryRequestsRotatingSecretAndUpdatesPool() {
        RequestedSecret startup = RequestedSecret.renewable(PATH);
        listener.onLeaseEvent(created(startup, "v-user-1", "pw-1"));
        assertThat(applied).isEmpty();
        assertThat(rotator.getCurrentUsername()).isEqualTo("v-user-1");

        listener.onLeaseEvent(new SecretLeaseExpiredEvent(startup, lease()));

        ArgumentCaptor<RequestedSecret> secret = ArgumentCaptor.forClass(RequestedSecret.class);
        verify(container).addRequestedSecret(secret.capture());
        assertThat(secret.getValue().getMode()).isEqualTo(RequestedSecret.Mode.ROTATE);
        assertThat(secret.getValue().getPath()).isEqualTo(PATH);
        assertThat(applied).containsExactly("v-user-2:pw-2");
        assertThat(rotator.getCurrentUsername()).isEqualTo("v-user-2");

        ArgumentCaptor<DatabaseCredentialsRotatedEvent> event = ArgumentCaptor
            .forClass(DatabaseCredentialsRotatedEvent.class);
        verify(publisher).publishEvent(event.capture());
        assertThat(event.getValue().getPreviousUsername()).isEqualTo("v-user-1");
        assertThat(event.getValue().getUsername()).isEqualTo("v-user-2");
    }

    @Test
    void containerDrivenRotationIsApplied() {
        rotator.rotateNow("test");
        ArgumentCaptor<RequestedSecret> secret = ArgumentCaptor.forClass(RequestedSecret.class);
        verify(container).addRequestedSecret(secret.capture());

        // later the container rotates on its own when the lease hits max TTL
        listener.onLeaseEvent(created(secret.getValue(), "v-user-3", "pw-3"));

        assertThat(applied).containsExactly("v-user-2:pw-2", "v-user-3:pw-3");
    }

    @Test
    void tokenChangeRotatesOnDemand() {
        rotator.onTokenChanged(VaultToken.of("t2"));
        verify(container).addRequestedSecret(any(RequestedSecret.class));

        rotator.onTokenChanged(VaultToken.of("t3"));
        verify(container).rotate(isA(RequestedSecret.class));
    }

    @Test
    void startupLeaseExpiryIgnoredOnceRotatingSecretExists() {
        rotator.rotateNow("test");
        listener.onLeaseEvent(new SecretLeaseExpiredEvent(RequestedSecret.renewable(PATH), lease()));

        verify(container, times(1)).addRequestedSecret(any(RequestedSecret.class));
        verify(container, never()).rotate(any(RequestedSecret.class));
    }

    @Test
    void otherPathsAreIgnored() {
        listener.onLeaseEvent(new SecretLeaseExpiredEvent(RequestedSecret.renewable("database/creds/other"), lease()));

        verify(container, never()).addRequestedSecret(any(RequestedSecret.class));
        assertThat(applied).isEmpty();
    }

    @Test
    void eventsIgnoredAfterDestroy() {
        rotator.destroy();
        listener.onLeaseEvent(new SecretLeaseExpiredEvent(RequestedSecret.renewable(PATH), lease()));

        verify(container, never()).addRequestedSecret(any(RequestedSecret.class));
    }

    private static SecretLeaseCreatedEvent created(RequestedSecret secret, String username, String password) {
        return new SecretLeaseCreatedEvent(secret, lease(), Map.of("username", username, "password", password));
    }

    private static Lease lease() {
        return Lease.of("database/creds/my-app-rw/abc", Duration.ofHours(1), true);
    }
}
