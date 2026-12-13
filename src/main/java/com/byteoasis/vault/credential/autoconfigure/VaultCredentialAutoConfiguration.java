package com.byteoasis.vault.credential.autoconfigure;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.core.lease.SecretLeaseContainer;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.database.DatabaseCredentialRotator;
import com.byteoasis.vault.credential.database.DatabaseCredentialUpdater;
import com.byteoasis.vault.credential.database.HikariCredentialUpdater;
import com.byteoasis.vault.credential.token.TokenChangeListener;
import com.byteoasis.vault.credential.token.VaultTokenLifecycleWatcher;

/**
 * Auto-configuration for Vault token monitoring and dynamic database credential rotation.
 */
@AutoConfiguration
@ConditionalOnClass({ SessionManager.class, SecretLeaseContainer.class })
@ConditionalOnProperty(prefix = "vault.credential", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(VaultCredentialProperties.class)
public class VaultCredentialAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(VaultCredentialAutoConfiguration.class);

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "spring.cloud.vault.enabled", havingValue = "true", matchIfMissing = true)
    static class VaultEnabledConfiguration {

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = "vault.credential.token", name = "enabled", havingValue = "true",
                matchIfMissing = true)
        VaultTokenLifecycleWatcher vaultTokenLifecycleWatcher(ObjectProvider<SessionManager> sessionManager,
                ObjectProvider<TokenChangeListener> listeners, VaultCredentialProperties properties,
                Environment environment) {
            String authentication = environment.getProperty("spring.cloud.vault.authentication", "TOKEN");
            if ("TOKEN".equalsIgnoreCase(authentication)) {
                log.warn("spring.cloud.vault.authentication=TOKEN cannot re-login when the token reaches its max TTL. "
                        + "Use APPROLE, CERT or another re-authenticating method in production.");
            }
            return new VaultTokenLifecycleWatcher(sessionManager, listeners, properties.getToken().isEagerRelogin());
        }

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = "vault.credential.database", name = "enabled", havingValue = "true",
                matchIfMissing = true)
        DatabaseCredentialRotator databaseCredentialRotator(ObjectProvider<SecretLeaseContainer> container,
                ObjectProvider<DatabaseCredentialUpdater> updater, ApplicationEventPublisher eventPublisher,
                VaultCredentialProperties properties, Environment environment) {
            if (!environment.getProperty("spring.cloud.vault.config.lifecycle.enabled", Boolean.class, true)) {
                log.warn("spring.cloud.vault.config.lifecycle.enabled=false: Vault leases are not renewed or rotated");
            }
            DatabaseCredentialUpdater credentialUpdater = updater.getIfAvailable(() -> (username, password) -> log
                .warn("No DatabaseCredentialUpdater available; rotated credentials for user '{}' were not applied",
                        username));
            return new DatabaseCredentialRotator(container, credentialUpdater, eventPublisher,
                    properties.getDatabase(), resolvePath(properties.getDatabase(), environment));
        }

        static String resolvePath(VaultCredentialProperties.Database database, Environment environment) {
            if (StringUtils.hasText(database.getPath())) {
                return database.getPath();
            }
            String role = environment.getProperty("spring.cloud.vault.database.role");
            if (!StringUtils.hasText(role)) {
                return null;
            }
            String backend = environment.getProperty("spring.cloud.vault.database.backend", "database");
            boolean staticRole = environment.getProperty("spring.cloud.vault.database.static-role", Boolean.class,
                    false);
            if (staticRole) {
                log.warn("spring.cloud.vault.database.static-role=true: static credentials are not leased; "
                        + "rotation is handled by Vault on its rotation period, not by this starter");
                return null;
            }
            return backend + "/creds/" + role;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HikariDataSource.class)
    static class HikariConfiguration {

        @Bean
        @ConditionalOnMissingBean
        DatabaseCredentialUpdater hikariCredentialUpdater(ObjectProvider<DataSource> dataSource) {
            return new HikariCredentialUpdater(dataSource);
        }
    }
}
