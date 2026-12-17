package com.byteoasis.vault.credential.autoconfigure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.vault.authentication.SessionManager;

import com.byteoasis.vault.credential.VaultCredentialProperties;
import com.byteoasis.vault.credential.token.TokenChangeListener;
import com.byteoasis.vault.credential.token.VaultTokenLifecycleWatcher;

/** The Vault login token: keep it on network errors, log in again right away when it is dropped. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = { "spring.cloud.vault.enabled", "vault.credential.token.enabled" },
        havingValue = "true", matchIfMissing = true)
class TokenConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TokenConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    VaultTokenLifecycleWatcher vaultTokenLifecycleWatcher(ObjectProvider<SessionManager> sessionManager,
            ObjectProvider<TokenChangeListener> listeners, VaultCredentialProperties properties,
            Environment environment) {
        String authentication = environment.getProperty("spring.cloud.vault.authentication", "TOKEN");
        if ("TOKEN".equalsIgnoreCase(authentication)) {
            log.warn("spring.cloud.vault.authentication=TOKEN cannot re-login when the token reaches its max TTL. "
                    + "Use CERT, APPROLE or another re-authenticating method in production.");
        }
        return new VaultTokenLifecycleWatcher(sessionManager, listeners, properties.getToken().isEagerRelogin(),
                properties.getToken().isRetainOnIoError());
    }
}
