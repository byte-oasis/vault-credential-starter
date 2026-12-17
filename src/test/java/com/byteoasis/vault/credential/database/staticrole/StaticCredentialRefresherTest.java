package com.byteoasis.vault.credential.database.staticrole;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.database.DatabaseCredentialsRotatedEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StaticCredentialRefresherTest {

    private static final String PATH = "database/static-creds/my-app";

    private final VaultOperations vault = mock(VaultOperations.class);

    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);

    private final List<String> applied = new ArrayList<>();

    private final MutableClock clock = new MutableClock();

    private StaticCredentialRefresher refresher;

    @BeforeEach
    void setUp() {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.registerSingleton("vault", vault);
        refresher = new StaticCredentialRefresher(beanFactory.getBeanProvider(VaultOperations.class),
                (username, password) -> applied.add(username + ":" + password), publisher,
                new VaultCredentialProperties().getDatabase(), PATH, clock);
    }

    private void vaultAnswers(String password, long ttlSeconds) {
        VaultResponse response = new VaultResponse();
        response.setData(Map.of("username", "app_user", "password", password, "ttl", ttlSeconds,
                "rotation_period", 86400, "last_vault_rotation", "2026-12-14T00:00:00Z"));
        when(vault.read(PATH)).thenReturn(response);
    }

    @Test
    void startupAppliesThePasswordAndPlansTheNextReadJustAfterTheRotation() {
        vaultAnswers("p1", 60);
        assertThat(refresher.readAndPlan("startup")).isEqualTo(Duration.ofSeconds(62));
        assertThat(applied).containsExactly("app_user:p1");
        verify(publisher, never()).publishEvent(any(Object.class));
    }

    @Test
    void unchangedPasswordIsNotAppliedAgain() {
        vaultAnswers("p1", 60);
        refresher.readAndPlan("startup");
        clock.advance(Duration.ofSeconds(62));
        vaultAnswers("p1", 86_398);
        refresher.readAndPlan("scheduled");
        assertThat(applied).containsExactly("app_user:p1");
        verify(publisher, never()).publishEvent(any(Object.class));
    }

    @Test
    void rotatedPasswordIsAppliedAndPublished() {
        vaultAnswers("p1", 60);
        refresher.readAndPlan("startup");
        clock.advance(Duration.ofSeconds(62));
        vaultAnswers("p2", 86_398);
        refresher.readAndPlan("scheduled read after rotation");

        assertThat(applied).containsExactly("app_user:p1", "app_user:p2");
        ArgumentCaptor<DatabaseCredentialsRotatedEvent> event = ArgumentCaptor.forClass(DatabaseCredentialsRotatedEvent.class);
        verify(publisher).publishEvent(event.capture());
        assertThat(event.getValue().getPath()).isEqualTo(PATH);
        assertThat(event.getValue().getUsername()).isEqualTo("app_user");
        assertThat(event.getValue().getLeaseId()).isNull();
        assertThat(event.getValue().getReason()).isEqualTo("scheduled read after rotation");
    }

    @Test
    void overdueRotationIsCheckedAgainSoonWithBackOff() {
        vaultAnswers("p1", 0); // ttl reached 0 but Vault has not rotated yet
        assertThat(refresher.readAndPlan("startup")).isEqualTo(Duration.ofSeconds(2));
        assertThat(refresher.readAndPlan("scheduled")).isEqualTo(Duration.ofSeconds(4));
        assertThat(refresher.readAndPlan("scheduled")).isEqualTo(Duration.ofSeconds(8));

        vaultAnswers("p2", 86_400); // Vault caught up
        assertThat(refresher.readAndPlan("scheduled")).isEqualTo(Duration.ofMinutes(5));
        assertThat(applied).containsExactly("app_user:p1", "app_user:p2");

        vaultAnswers("p2", 0);
        assertThat(refresher.readAndPlan("scheduled")).isEqualTo(Duration.ofSeconds(4));
    }

    @Test
    void longTtlIsCappedAtTheMaxCheckInterval() {
        vaultAnswers("p1", 86_400);
        assertThat(refresher.readAndPlan("startup")).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void vaultErrorKeepsThePasswordAndRetries() {
        vaultAnswers("p1", 60);
        refresher.readAndPlan("startup");
        when(vault.read(PATH)).thenThrow(new IllegalStateException("I/O error: connection refused"));
        assertThat(refresher.readAndPlan("scheduled")).isEqualTo(Duration.ofSeconds(30));
        assertThat(refresher.getCurrent().password()).isEqualTo("p1");
    }

    @Test
    void refusedLoginRereadsVaultAtMostEveryTenSeconds() {
        vaultAnswers("p1", 3_600);
        refresher.readAndPlan("startup");
        vaultAnswers("p2", 86_400); // forced rotation

        clock.advance(Duration.ofSeconds(5));
        assertThat(refresher.refreshAfterAuthFailure("p1")).isNull();

        clock.advance(Duration.ofSeconds(5));
        StaticCredentials newer = refresher.refreshAfterAuthFailure("p1");
        assertThat(newer.password()).isEqualTo("p2");
        assertThat(applied).containsExactly("app_user:p1", "app_user:p2");

        // a second caller that still used p1 gets the new password without another Vault read
        assertThat(refresher.refreshAfterAuthFailure("p1").password()).isEqualTo("p2");
        assertThat(applied).hasSize(2);
    }

    @Test
    void refusedLoginWithUnchangedPasswordGivesNothingNew() {
        vaultAnswers("p1", 3_600);
        refresher.readAndPlan("startup");
        clock.advance(Duration.ofSeconds(11));
        assertThat(refresher.refreshAfterAuthFailure("p1")).isNull();
    }

    @Test
    void toStringNeverShowsThePassword() {
        vaultAnswers("secret-password", 60);
        refresher.readAndPlan("startup");
        assertThat(refresher.getCurrent().toString()).contains("app_user").doesNotContain("secret-password");
    }
}
