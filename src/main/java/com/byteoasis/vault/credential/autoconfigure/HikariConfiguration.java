package com.byteoasis.vault.credential.autoconfigure;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.byteoasis.vault.credential.database.DatabaseCredentialUpdater;
import com.byteoasis.vault.credential.database.HikariCredentialUpdater;

/** Shared by both modes: apply new credentials to the HikariCP pool. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(HikariDataSource.class)
class HikariConfiguration {

    @Bean
    @ConditionalOnMissingBean
    DatabaseCredentialUpdater hikariCredentialUpdater(ObjectProvider<DataSource> dataSource) {
        return new HikariCredentialUpdater(dataSource);
    }
}
