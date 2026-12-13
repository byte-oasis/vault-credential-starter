package com.byteoasis.vault.credential.database;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

class HikariCredentialUpdaterTest {

    @Test
    void updatesCredentialsOnHikariDataSource() {
        try (HikariDataSource dataSource = new HikariDataSource()) {
            dataSource.setUsername("old");
            dataSource.setPassword("old-pw");

            DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
            beanFactory.registerSingleton("dataSource", dataSource);

            new HikariCredentialUpdater(beanFactory.getBeanProvider(DataSource.class)).update("new", "new-pw");

            assertThat(dataSource.getUsername()).isEqualTo("new");
            assertThat(dataSource.getPassword()).isEqualTo("new-pw");
        }
    }

    @Test
    void noDataSourceIsTolerated() {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        new HikariCredentialUpdater(beanFactory.getBeanProvider(DataSource.class)).update("u", "p");
    }
}
