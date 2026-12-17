package com.byteoasis.vault.credential.autoconfigure;

import org.junit.jupiter.api.Test;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.vault.authentication.LifecycleAwareSessionManager;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.support.VaultToken;

import com.byteoasis.vault.credential.database.dynamic.DatabaseCredentialRotator;
import com.byteoasis.vault.credential.database.DatabaseCredentialUpdater;
import com.byteoasis.vault.credential.database.staticrole.StaticCredentialRefresher;
import com.byteoasis.vault.credential.database.staticrole.StaticRoleHikariPostProcessor;
import com.byteoasis.vault.credential.token.VaultTokenLifecycleWatcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VaultCredentialAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(VaultCredentialAutoConfiguration.class))
        .withBean(SessionManager.class, VaultCredentialAutoConfigurationTest::sessionManager)
        .withBean(SecretLeaseContainer.class, () -> mock(SecretLeaseContainer.class))
        .withPropertyValues("spring.cloud.vault.authentication=APPROLE", "spring.cloud.vault.database.role=my-app-rw");

    @Test
    void registersBeansByDefault() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(VaultTokenLifecycleWatcher.class);
            assertThat(context).hasSingleBean(DatabaseCredentialRotator.class);
            assertThat(context).hasSingleBean(DatabaseCredentialUpdater.class);
            assertThat(context.getBean(DatabaseCredentialRotator.class).getPath())
                .isEqualTo("database/creds/my-app-rw");
        });
    }

    @Test
    void customBackendAndExplicitPath() {
        runner.withPropertyValues("spring.cloud.vault.database.backend=postgres")
            .run(context -> assertThat(context.getBean(DatabaseCredentialRotator.class).getPath())
                .isEqualTo("postgres/creds/my-app-rw"));

        runner.withPropertyValues("vault.credential.database.path=db/creds/custom")
            .run(context -> assertThat(context.getBean(DatabaseCredentialRotator.class).getPath())
                .isEqualTo("db/creds/custom"));
    }

    @Test
    void disabledByProperty() {
        runner.withPropertyValues("vault.credential.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(VaultTokenLifecycleWatcher.class);
            assertThat(context).doesNotHaveBean(DatabaseCredentialRotator.class);
        });
    }

    @Test
    void disabledWhenVaultDisabled() {
        runner.withPropertyValues("spring.cloud.vault.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(VaultTokenLifecycleWatcher.class);
            assertThat(context).doesNotHaveBean(DatabaseCredentialRotator.class);
        });
    }

    @Test
    void featuresCanBeToggledIndividually() {
        runner.withPropertyValues("vault.credential.database.enabled=false").run(context -> {
            assertThat(context).hasSingleBean(VaultTokenLifecycleWatcher.class);
            assertThat(context).doesNotHaveBean(DatabaseCredentialRotator.class);
        });
        runner.withPropertyValues("vault.credential.token.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(VaultTokenLifecycleWatcher.class);
            assertThat(context).hasSingleBean(DatabaseCredentialRotator.class);
        });
    }

    @Test
    void staticRoleUsesTheRefresherInsteadOfTheRotator() {
        runner.withBean(VaultOperations.class, () -> mock(VaultOperations.class))
            .withPropertyValues("spring.cloud.vault.database.static-role=true")
            .run(context -> {
                assertThat(context).doesNotHaveBean(DatabaseCredentialRotator.class);
                assertThat(context).hasSingleBean(StaticCredentialRefresher.class);
                assertThat(context).hasSingleBean(StaticRoleHikariPostProcessor.class);
                assertThat(context.getBean(StaticCredentialRefresher.class).getPath())
                    .isEqualTo("database/static-creds/my-app-rw");
            });
    }

    @Test
    void staticCredsPathSelectsStaticMode() {
        runner.withBean(VaultOperations.class, () -> mock(VaultOperations.class))
            .withPropertyValues("vault.credential.database.path=postgres/static-creds/legacy")
            .run(context -> {
                assertThat(context).doesNotHaveBean(DatabaseCredentialRotator.class);
                assertThat(context.getBean(StaticCredentialRefresher.class).getPath())
                    .isEqualTo("postgres/static-creds/legacy");
            });
    }

    @Test
    void authFailureRetryCanBeTurnedOff() {
        runner.withBean(VaultOperations.class, () -> mock(VaultOperations.class))
            .withPropertyValues("spring.cloud.vault.database.static-role=true",
                    "vault.credential.database.static-role.retry-on-auth-failure=false")
            .run(context -> {
                assertThat(context).hasSingleBean(StaticCredentialRefresher.class);
                assertThat(context).doesNotHaveBean(StaticRoleHikariPostProcessor.class);
            });
    }

    @Test
    void dynamicRoleHasNoStaticBeans() {
        runner.run(context -> {
            assertThat(context).doesNotHaveBean(StaticCredentialRefresher.class);
            assertThat(context).doesNotHaveBean(StaticRoleHikariPostProcessor.class);
        });
    }

    private static SessionManager sessionManager() {
        LifecycleAwareSessionManager manager = mock(LifecycleAwareSessionManager.class);
        when(manager.getSessionToken()).thenReturn(VaultToken.of("t1"));
        return manager;
    }
}
