package com.byteoasis.vault.credential.it;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.vault.core.VaultOperations;

import com.byteoasis.vault.credential.database.DatabaseCredentialsRotatedEvent;
import com.byteoasis.vault.credential.database.staticrole.StaticCredentialRefresher;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end against real Vault and PostgreSQL in Docker: a static role rotated every 20 seconds, picked up with no
 * restart, and a forced rotation recovered by one retried login.
 */
@SpringBootTest(classes = StaticRoleIntegrationTest.TestApp.class)
@EnabledIf("dockerAvailable")
class StaticRoleIntegrationTest {

    private static final List<String> PROPERTIES = List.of("spring.config.import", "spring.cloud.vault.uri",
            "spring.cloud.vault.token", "spring.cloud.vault.authentication", "spring.cloud.vault.kv.enabled",
            "spring.cloud.vault.database.enabled", "spring.cloud.vault.database.static-role",
            "spring.cloud.vault.database.role", "spring.cloud.vault.database.backend", "spring.datasource.url",
            "vault.credential.database.static-role.read-after-rotation",
            "vault.credential.database.static-role.min-reread-interval");

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {

        /** Collects rotation events; they are published from the refresher's own thread. */
        @Bean
        RotationEvents rotationEvents() {
            return new RotationEvents();
        }
    }

    static class RotationEvents {

        final List<DatabaseCredentialsRotatedEvent> received = new CopyOnWriteArrayList<>();

        @EventListener
        void on(DatabaseCredentialsRotatedEvent event) {
            received.add(event);
        }
    }

    @Autowired
    DataSource dataSource;

    @Autowired
    StaticCredentialRefresher refresher;

    @Autowired
    VaultOperations vault;

    @Autowired
    RotationEvents events;

    static boolean dockerAvailable() {
        return StaticRoleInfrastructure.dockerAvailable();
    }

    @BeforeAll
    static void startInfrastructure() throws Exception {
        StaticRoleInfrastructure.start();
        // System properties, because the vault:// import is resolved before the test context's own properties
        System.setProperty("spring.config.import", "vault://");
        System.setProperty("spring.cloud.vault.uri", StaticRoleInfrastructure.vaultAddr());
        System.setProperty("spring.cloud.vault.token", "root");
        System.setProperty("spring.cloud.vault.authentication", "TOKEN");
        System.setProperty("spring.cloud.vault.kv.enabled", "false");
        System.setProperty("spring.cloud.vault.database.enabled", "true");
        System.setProperty("spring.cloud.vault.database.static-role", "true");
        System.setProperty("spring.cloud.vault.database.role", StaticRoleInfrastructure.ROLE);
        System.setProperty("spring.cloud.vault.database.backend", "database");
        System.setProperty("spring.datasource.url", StaticRoleInfrastructure.jdbcUrl());
        System.setProperty("vault.credential.database.static-role.read-after-rotation", "1s");
        System.setProperty("vault.credential.database.static-role.min-reread-interval", "1s");
    }

    @AfterAll
    static void clearProperties() {
        PROPERTIES.forEach(System::clearProperty);
    }

    @Test
    void followsAScheduledRotation() throws Exception {
        assertThat(currentUser()).isEqualTo("app_user");
        String before = vaultPassword();

        waitUntil(Duration.ofSeconds(60), () -> !vaultPassword().equals(before));
        String after = vaultPassword();

        // the refresher reads again ttl + 1 s after its previous read, and pushes the password into Hikari
        waitUntil(Duration.ofSeconds(30), () -> after.equals(hikari().getPassword()));
        assertThat(refresher.getCurrent().password()).isEqualTo(after);

        hikari().getHikariPoolMXBean().softEvictConnections();
        assertThat(currentUser()).isEqualTo("app_user");
        assertThat(events.received).anySatisfy(e -> assertThat(e.getUsername()).isEqualTo("app_user"));
    }

    @Test
    void recoversFromAForcedRotation() throws Exception {
        assertThat(currentUser()).isEqualTo("app_user");
        Thread.sleep(1_100); // let min-reread-interval (1 s) pass since the last read

        StaticRoleInfrastructure.forceRotation();
        hikari().getHikariPoolMXBean().softEvictConnections();

        // the first new connection is refused, Vault is re-read, and that login is retried once
        assertThat(currentUser()).isEqualTo("app_user");
        assertThat(hikari().getPassword()).isEqualTo(vaultPassword());
    }

    private HikariDataSource hikari() {
        try {
            return dataSource.unwrap(HikariDataSource.class);
        }
        catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String currentUser() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select current_user")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private String vaultPassword() {
        return (String) vault.read("database/static-creds/" + StaticRoleInfrastructure.ROLE).getData().get("password");
    }

    private static void waitUntil(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("Condition not met within " + timeout);
            }
            Thread.sleep(500);
        }
    }
}
