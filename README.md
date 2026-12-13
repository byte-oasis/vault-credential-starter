# vault-credential-starter

A Spring Boot **4.2** / Java **21** starter that keeps your app's HashiCorp Vault **token** and **dynamic database credentials** alive for the whole life of the app. Credentials are swapped in HikariCP with no downtime.

Built on Spring Cloud Vault (`2026.0.x`). Add the dependency, configure Vault as usual, and the starter handles the lifecycle.

## What it does

| Concern | Spring Cloud Vault alone | With this starter |
| --- | --- | --- |
| Token renewal | Renewed until `token_max_ttl` | Same, plus logging of renewals and failures |
| Token at max TTL | Dropped. Re-login happens on the *next* Vault call | **Eager re-login** right away (AppRole, Cert, …) |
| DB lease renewal | Renewed until the role's `max_ttl` | Same |
| DB lease at `max_ttl` | Nothing happens. The DB user expires and connections start failing | Switches to a **rotating** secret and pushes new credentials into HikariCP |
| Token replaced by re-login | DB lease still belongs to the old token, so Vault **revokes it** when that token dies | DB credentials are **rotated under the new token** right away |
| Pool update | Not handled | `HikariConfigMXBean` username/password swap + `softEvictConnections()` |

Every rotation publishes a `DatabaseCredentialsRotatedEvent` (username, lease id, TTL, reason; never the password).

```mermaid
sequenceDiagram
    participant App
    participant Vault
    participant PG as PostgreSQL
    App->>Vault: login (AppRole)
    App->>Vault: read database/creds/role (lease L1, token T1)
    Vault->>PG: CREATE ROLE v-...-1
    loop until max_ttl
        App->>Vault: renew token T1 / lease L1
    end
    Vault-->>App: L1 cannot be renewed (max_ttl)
    App->>Vault: read database/creds/role (lease L2)
    App->>App: Hikari setUsername/setPassword + softEvict
    Vault-->>App: T1 cannot be renewed (token max TTL)
    App->>Vault: re-login (token T2)
    App->>Vault: rotate: read database/creds/role under T2
    App->>App: Hikari swap again
    Vault->>PG: DROP ROLE v-...-1 (old lease revoked)
```

## Installation

The artifact is published to GitHub Packages:

```xml
<repositories>
    <repository>
        <id>github-byte-oasis</id>
        <url>https://maven.pkg.github.com/byte-oasis/vault-credential-starter</url>
    </repository>
</repositories>

<dependency>
    <groupId>com.byteoasis</groupId>
    <artifactId>vault-credential-starter</artifactId>
    <version>0.1.0</version>
</dependency>
```

> GitHub Packages requires authentication even for public packages. Add a `github-byte-oasis` server with a PAT (`read:packages`) to `~/.m2/settings.xml`.

The starter brings `spring-cloud-starter-vault-config` and `spring-cloud-vault-config-databases` with it. Your app still needs a JDBC driver and `spring-boot-starter-jdbc` (or `-data-jpa`). Import the Spring Cloud BOM `2026.0.x` in the consuming app so the versions line up.

## Configuration (consuming app)

```yaml
spring:
  config:
    import: vault://
  cloud:
    vault:
      uri: https://vault.internal:8200
      authentication: APPROLE            # must be able to re-login; TOKEN cannot
      app-role:
        role-id: ${VAULT_ROLE_ID}
        secret-id: ${VAULT_SECRET_ID}
      session:
        lifecycle:
          enabled: true
          refresh-before-expiry: 1m      # renew the token well before it expires
          expiry-threshold: 2m           # treat token as expired 2m before max TTL -> re-login in time
      config:
        lifecycle:
          enabled: true
          min-renewal: 30s
          expiry-threshold: 5m           # rotate DB credentials 5m before the lease dies
          lease-strategy: retain-on-error
      database:
        enabled: true
        backend: database
        role: my-app-rw
  datasource:
    url: jdbc:postgresql://pg-host:5432/mydb?sslmode=require
    hikari:
      max-lifetime: 30m                  # keep below the role's default_ttl

# Starter options (all optional, defaults shown)
vault:
  credential:
    enabled: true
    token:
      enabled: true
      eager-relogin: true
    database:
      enabled: true
      path:                              # default: ${backend}/creds/${role}
      username-key: username
      password-key: password
      rotate-on-lease-expiry: true
      rotate-on-token-change: true
```

> [!IMPORTANT]
> Keep the AppRole `secret_id` usable for the whole app lifetime (`secret_id_ttl=0` / `secret_id_num_uses=0`, ideally bound with `secret_id_bound_cidrs`), or have something rotate it. Re-login needs it every time the token reaches `token_max_ttl`.

## Extension points

- **`DatabaseCredentialUpdater`**: register your own bean to handle several data sources or a non-Hikari pool. The default `HikariCredentialUpdater` updates the primary `DataSource`.
- **`TokenChangeListener`**: get a callback after every Vault re-login.
- **`DatabaseCredentialsRotatedEvent`**: an `@EventListener` hook for metrics and auditing.
- **`DatabaseCredentialRotator#rotateNow(reason)`**: rotate on demand (for example from an admin endpoint).

## Vault / PostgreSQL side (summary)

```bash
vault write database/roles/my-app-rw db_name=my-postgres default_ttl=1h max_ttl=24h \
  creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE app_rw;" \
  renew_statements="ALTER ROLE \"{{name}}\" VALID UNTIL '{{expiration}}';" \
  revocation_statements="REVOKE app_rw FROM \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";"

vault write auth/approle/role/my-app token_policies=my-app-policy token_ttl=1h token_max_ttl=24h
```

Dynamic users get only DML through the `app_rw` group role. Run schema migrations with a persistent owner role so `DROP ROLE` never hits object-ownership errors. On PostgreSQL 16+, run `GRANT app_rw TO vault_admin WITH ADMIN OPTION`.

## Limitations

- Supports one dynamic-credential path (the primary data source). For several databases, provide your own `DatabaseCredentialUpdater` or rotator.
- Static roles (`static-creds/`) aren't leased, so this starter doesn't manage them.
- The `spring.datasource.*` values in the `Environment` stay at the startup credentials. Only the live pool is updated.

## Build

```bash
mvn verify    # JDK 21+
```

Releases: create a GitHub release with tag `vX.Y.Z`. The `Publish` workflow then deploys to GitHub Packages.
