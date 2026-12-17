package com.byteoasis.vault.credential.autoconfigure;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

import com.byteoasis.vault.credential.VaultCredentialProperties;

/** Decides between static and dynamic mode and resolves the Vault path to read. */
final class DatabaseRole {

    private DatabaseRole() {
    }

    /** True when the configured role is a static role. */
    static boolean isStatic(Environment environment) {
        String path = environment.getProperty("vault.credential.database.path");
        if (StringUtils.hasText(path)) {
            return path.contains("/static-creds/");
        }
        return environment.getProperty("spring.cloud.vault.database.static-role", Boolean.class, false);
    }

    /** {@code vault.credential.database.path}, or {@code <backend>/static-creds/<role>} / {@code <backend>/creds/<role>}. */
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

    static class StaticCondition extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isStatic(context.getEnvironment()) ? ConditionOutcome.match("static Vault database role")
                    : ConditionOutcome.noMatch("dynamic Vault database role");
        }
    }

    static class DynamicCondition extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isStatic(context.getEnvironment()) ? ConditionOutcome.noMatch("static Vault database role")
                    : ConditionOutcome.match("dynamic Vault database role");
        }
    }
}
