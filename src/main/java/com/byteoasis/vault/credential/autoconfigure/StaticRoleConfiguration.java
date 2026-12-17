package com.byteoasis.vault.credential.autoconfigure;

import java.time.Clock;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.vault.core.VaultOperations;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.database.DatabaseCredentialUpdater;
import com.byteoasis.vault.credential.database.staticrole.StaticCredentialRefresher;
import com.byteoasis.vault.credential.database.staticrole.StaticRoleHikariPostProcessor;

/** Static role: re-read {@code static-creds/<role>} after each rotation and on refused logins. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = { "spring.cloud.vault.enabled", "vault.credential.database.enabled" },
        havingValue = "true", matchIfMissing = true)
@Conditional(DatabaseRole.StaticCondition.class)
class StaticRoleConfiguration {

    private static final Logger log = LoggerFactory.getLogger(StaticRoleConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    StaticCredentialRefresher staticCredentialRefresher(ObjectProvider<VaultOperations> vault,
            ObjectProvider<DatabaseCredentialUpdater> updater, ApplicationEventPublisher eventPublisher,
            VaultCredentialProperties properties, Environment environment) {
        DatabaseCredentialUpdater credentialUpdater = updater.getIfAvailable(() -> (username, password) -> log
            .warn("No DatabaseCredentialUpdater available; the new password for user '{}' was not applied",
                    username));
        return new StaticCredentialRefresher(vault, credentialUpdater, eventPublisher, properties.getDatabase(),
                DatabaseRole.resolvePath(properties.getDatabase(), environment, true), Clock.systemUTC());
    }

    /** Wraps Hikari's data source so a refused login re-reads Vault and retries once. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HikariDataSource.class)
    @ConditionalOnProperty(prefix = "vault.credential.database.static-role", name = "retry-on-auth-failure",
            havingValue = "true", matchIfMissing = true)
    static class RetryOnAuthFailureConfiguration {

        @Bean
        static StaticRoleHikariPostProcessor staticRoleHikariPostProcessor(
                ObjectProvider<StaticCredentialRefresher> refresher) {
            return new StaticRoleHikariPostProcessor(refresher);
        }
    }
}
