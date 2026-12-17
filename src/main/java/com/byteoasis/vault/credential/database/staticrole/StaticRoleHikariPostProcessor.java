package com.byteoasis.vault.credential.database.staticrole;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;

/**
 * Before a Hikari pool starts, gives it a {@link RetryOnAuthFailureDataSource} built from its JDBC URL, so a
 * connection refused because of a forced rotation is retried once with the password re-read from Vault. The bean
 * stays a {@link HikariDataSource}, and its username and password are still the ones Hikari logs in with.
 */
public class StaticRoleHikariPostProcessor implements BeanPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(StaticRoleHikariPostProcessor.class);

    private final ObjectProvider<StaticCredentialRefresher> refresher;

    public StaticRoleHikariPostProcessor(ObjectProvider<StaticCredentialRefresher> refresher) {
        this.refresher = refresher;
    }

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof HikariDataSource hikari && !hikari.isRunning() && hikari.getDataSource() == null
                && hikari.getJdbcUrl() != null) {
            hikari.setDataSource(new RetryOnAuthFailureDataSource(hikari.getJdbcUrl(), hikari.getDriverClassName(),
                    hikari.getDataSourceProperties(), refresher::getObject));
            log.debug("DataSource '{}' retries once with a re-read Vault password when a login is refused", beanName);
        }
        return bean;
    }
}
