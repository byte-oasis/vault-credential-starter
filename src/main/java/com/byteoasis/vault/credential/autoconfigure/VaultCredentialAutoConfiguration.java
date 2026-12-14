package com.byteoasis.vault.credential.autoconfigure;

import java.time.Clock;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.lease.SecretLeaseContainer;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.database.DatabaseCredentialRotator;
import com.byteoasis.vault.credential.database.DatabaseCredentialUpdater;
import com.byteoasis.vault.credential.database.HikariCredentialUpdater;
import com.byteoasis.vault.credential.database.StaticCredentialRefresher;
import com.byteoasis.vault.credential.database.StaticRoleHikariPostProcessor;
import com.byteoasis.vault.credential.token.TokenChangeListener;
import com.byteoasis.vault.credential.token.VaultTokenLifecycleWatcher;

/**
 * Auto-configuration for Vault token monitoring and database credential rotation: dynamic roles
 * ({@link DatabaseCredentialRotator}) or static roles ({@link StaticCredentialRefresher}), chosen by
 * {@code spring.cloud.vault.database.static-role} or by a {@code vault.credential.database.path} containing
 * {@code /static-creds/}.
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
            return new VaultTokenLifecycleWatcher(sessionManager, listeners, properties.getToken().isEagerRelogin(),
                    properties.getToken().isRetainOnIoError());
        }

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = "vault.credential.database", name = "enabled", havingValue = "true",
                matchIfMissing = true)
        @Conditional(DynamicRoleCondition.class)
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
                    properties.getDatabase(), resolvePath(properties.getDatabase(), environment, false));
        }

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = "vault.credential.database", name = "enabled", havingValue = "true",
                matchIfMissing = true)
        @Conditional(StaticRoleCondition.class)
        StaticCredentialRefresher staticCredentialRefresher(ObjectProvider<VaultOperations> vault,
                ObjectProvider<DatabaseCredentialUpdater> updater, ApplicationEventPublisher eventPublisher,
                VaultCredentialProperties properties, Environment environment) {
            DatabaseCredentialUpdater credentialUpdater = updater.getIfAvailable(() -> (username, password) -> log
                .warn("No DatabaseCredentialUpdater available; the new password for user '{}' was not applied",
                        username));
            return new StaticCredentialRefresher(vault, credentialUpdater, eventPublisher, properties.getDatabase(),
                    resolvePath(properties.getDatabase(), environment, true), Clock.systemUTC());
        }

        static String resolvePath(VaultCredentialProperties.Database database, Environment environment,
                boolean staticRole) {
            if (StringUtils.hasText(database.getPath())) {
                return database.getPath();
            }
            String role = environment.getProperty("spring.cloud.vault.database.role");
            if (!StringUtils.hasText(role)) {
                return null;
            }
            String backend = environment.getProperty("spring.cloud.vault.database.backend", "database");
            return backend + (staticRole ? "/static-creds/" : "/creds/") + role;
        }
    }

    /** True when the configured role is a static role. */
    static boolean isStaticRole(Environment environment) {
        String path = environment.getProperty("vault.credential.database.path");
        if (StringUtils.hasText(path)) {
            return path.contains("/static-creds/");
        }
        return environment.getProperty("spring.cloud.vault.database.static-role", Boolean.class, false);
    }

    static class StaticRoleCondition extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isStaticRole(context.getEnvironment()) ? ConditionOutcome.match("static Vault database role")
                    : ConditionOutcome.noMatch("dynamic Vault database role");
        }
    }

    static class DynamicRoleCondition extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isStaticRole(context.getEnvironment()) ? ConditionOutcome.noMatch("static Vault database role")
                    : ConditionOutcome.match("dynamic Vault database role");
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

        @Bean
        @ConditionalOnProperty(name = { "spring.cloud.vault.enabled", "vault.credential.enabled",
                "vault.credential.database.enabled",
                "vault.credential.database.static-role.retry-on-auth-failure" }, havingValue = "true",
                matchIfMissing = true)
        @Conditional(StaticRoleCondition.class)
        static StaticRoleHikariPostProcessor staticRoleHikariPostProcessor(
                ObjectProvider<StaticCredentialRefresher> refresher) {
            return new StaticRoleHikariPostProcessor(refresher);
        }
    }
}
