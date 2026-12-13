package com.byteoasis.vault.credential.token;

import org.springframework.vault.support.VaultToken;

/**
 * Callback invoked after the Vault login token was replaced (re-login).
 */
@FunctionalInterface
public interface TokenChangeListener {

    void onTokenChanged(VaultToken newToken);
}
