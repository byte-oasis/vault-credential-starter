package com.byteoasis.vault.credential.it;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * PostgreSQL 17 and a dev-mode Vault 1.20 in Docker, with one static role on the existing user {@code app_user}
 * that Vault rotates every {@value #ROTATION_PERIOD}.
 */
final class StaticRoleInfrastructure {

    static final String ROLE = "app-static";

    static final String ROTATION_PERIOD = "20s";

    private static GenericContainer<?> postgres;

    private static GenericContainer<?> vault;

    private static String vaultAddr;

    private static String jdbcUrl;

    private StaticRoleInfrastructure() {
    }

    static boolean dockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        }
        catch (Throwable ex) {
            return false;
        }
    }

    static synchronized void start() throws Exception {
        if (vault != null) {
            return;
        }
        Network network = Network.newNetwork();
        postgres = new GenericContainer<>(DockerImageName.parse("postgres:17-alpine"))
            .withNetwork(network)
            .withNetworkAliases("postgres")
            .withEnv("POSTGRES_USER", "postgres")
            .withEnv("POSTGRES_PASSWORD", "postgres")
            .withEnv("POSTGRES_DB", "demo")
            .withExposedPorts(5432)
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2));
        vault = new GenericContainer<>(DockerImageName.parse("hashicorp/vault:1.20"))
            .withNetwork(network)
            .withEnv("VAULT_DEV_ROOT_TOKEN_ID", "root")
            .withEnv("VAULT_DEV_LISTEN_ADDRESS", "0.0.0.0:8200")
            .withExposedPorts(8200)
            .waitingFor(Wait.forHttp("/v1/sys/health").forStatusCode(200));
        postgres.start();
        vault.start();

        jdbcUrl = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/demo";
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "postgres", "postgres");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE ROLE app_user LOGIN PASSWORD 'initial'");
            statement.execute("GRANT CONNECT ON DATABASE demo TO app_user");
        }

        vaultAddr = "http://" + vault.getHost() + ":" + vault.getMappedPort(8200);
        post("sys/mounts/database", "{\"type\":\"database\"}");
        post("database/config/demo-pg", """
                {"plugin_name":"postgresql-database-plugin","allowed_roles":"%s",
                 "connection_url":"postgresql://{{username}}:{{password}}@postgres:5432/demo?sslmode=disable",
                 "username":"postgres","password":"postgres"}""".formatted(ROLE));
        post("database/static-roles/" + ROLE, """
                {"db_name":"demo-pg","username":"app_user","rotation_period":"%s"}""".formatted(ROTATION_PERIOD));
    }

    static String vaultAddr() {
        return vaultAddr;
    }

    static String jdbcUrl() {
        return jdbcUrl;
    }

    /** An operator forcing a rotation outside the schedule. */
    static void forceRotation() throws Exception {
        post("database/rotate-role/" + ROLE, "{}");
    }

    private static void post(String path, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(vaultAddr + "/v1/" + path))
            .header("X-Vault-Token", "root")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("Vault " + path + " -> " + response.statusCode() + ": " + response.body());
        }
    }
}
