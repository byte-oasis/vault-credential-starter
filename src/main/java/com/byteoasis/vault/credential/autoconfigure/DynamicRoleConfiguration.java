package com.byteoasis.vault.credential.autoconfigure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.vault.core.lease.SecretLeaseContainer;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.database.DatabaseCredentialUpdater;
import com.byteoasis.vault.credential.database.dynamic.DatabaseCredentialRotator;

/** Dynamic role: rotate the lease at max TTL and after a new Vault login. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = { "spring.cloud.vault.enabled", "vault.credential.database.enabled" },
        havingValue = "true", matchIfMissing = true)
@Conditional(DatabaseRole.DynamicCondition.class)
class DynamicRoleConfiguration {

    private static final Logger log = LoggerFactory.getLogger(DynamicRoleConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    DatabaseCredentialRotator databaseCredentialRotator(ObjectProvider<SecretLeaseContainer> container,
            ObjectProvider<DatabaseCredentialUpdater> updater, ApplicationEventPublisher eventPublisher,
            VaultCredentialProperties properties, Environment environment) {
        if (!environment.getProperty("spring.cloud.vault.config.lifecycle.enabled", Boolean.class, true)) {
            log.warn("spring.cloud.vault.config.lifecycle.enabled=false: Vault leases are not renewed or rotated");
        }
        DatabaseCredentialUpdater credentialUpdater = updater.getIfAvailable(() -> (username, password) -> log
            .warn("No DatabaseCredentialUpdater available; rotated credentials for user '{}' were not applied",
                    username));
        return new DatabaseCredentialRotator(container, credentialUpdater, eventPublisher, properties.getDatabase(),
                DatabaseRole.resolvePath(properties.getDatabase(), environment, false));
    }
}
