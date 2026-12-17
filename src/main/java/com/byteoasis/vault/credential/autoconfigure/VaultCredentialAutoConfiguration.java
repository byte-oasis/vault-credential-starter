package com.byteoasis.vault.credential.autoconfigure;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.core.lease.SecretLeaseContainer;

import com.byteoasis.vault.credential.VaultCredentialProperties;

/**
 * Entry point of the starter. Each concern has its own configuration class:
 * <ul>
 * <li>{@link TokenConfiguration}: keeps the Vault login token alive ({@code token} package),</li>
 * <li>{@link StaticRoleConfiguration}: follows a static role's password ({@code database.staticrole} package),</li>
 * <li>{@link DynamicRoleConfiguration}: rotates dynamic database users ({@code database.dynamic} package),</li>
 * <li>{@link HikariConfiguration}: applies new credentials to HikariCP ({@code database} package, shared).</li>
 * </ul>
 * Static or dynamic mode is chosen by {@code spring.cloud.vault.database.static-role}, or by a
 * {@code vault.credential.database.path} containing {@code /static-creds/} (see {@link DatabaseRole}).
 */
@AutoConfiguration
@ConditionalOnClass({ SessionManager.class, SecretLeaseContainer.class })
@ConditionalOnProperty(prefix = "vault.credential", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(VaultCredentialProperties.class)
@Import({ TokenConfiguration.class, StaticRoleConfiguration.class, DynamicRoleConfiguration.class,
        HikariConfiguration.class })
public class VaultCredentialAutoConfiguration {

}
