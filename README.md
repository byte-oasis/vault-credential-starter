# vault-credential-starter

A Spring Boot **4.2** / Java **21** starter that keeps a HashiCorp Vault **token** and the **database password** it reads alive for the whole life of the app, and swaps new credentials into HikariCP with no downtime.

This README describes the recommended setup:

- The app logs in to Vault with a **client certificate** (`authentication: CERT`). A certificate can be used any number of times, so logging in again always works.
- The token lasts **1 h** and is renewed every hour, up to a **24 h** cap. Then the app logs in again.
- The database password comes from a **static role**: one existing PostgreSQL user whose password Vault rotates every **1 h**.

Dynamic roles (a new database user per lease) are still supported; see [Dynamic roles](#dynamic-roles).

## Two clocks

The app runs two independent clocks. Neither depends on the other.

| Clock | Who drives it | Every | What happens |
| --- | --- | --- | --- |
| Token | Spring Vault (`LifecycleAwareSessionManager`) | 1 h, 5 s before expiry | `auth/token/renew-self`; once a day the 24 h cap is reached and the app logs in again with its certificate |
| Password | Vault (rotation queue) and this starter (`StaticCredentialRefresher`) | 1 h (`rotation_period`) | Vault runs `ALTER USER … PASSWORD`; the starter reads `static-creds/<role>` 2 s later and updates Hikari |

```mermaid
sequenceDiagram
    participant SV as Spring Vault
    participant St as Starter
    participant V as Vault
    participant H as HikariCP
    participant PG as PostgreSQL
    SV->>V: auth/cert/login (client.p12)
    V-->>SV: token T1, ttl 1h, max 24h
    St->>V: read database/static-creds/app-static (T1)
    V-->>St: app_user / p1, ttl 41m
    St->>H: setUsername/setPassword(p1)
    H->>PG: login app_user / p1
    loop every hour
        SV->>V: renew-self (5 s before expiry)
        V-->>SV: ttl 1h
    end
    Note over V,PG: rotation_period is up
    V->>PG: ALTER USER app_user PASSWORD p2
    Note over St: ttl + 2 s
    St->>V: read static-creds
    V-->>St: app_user / p2, ttl 60m
    St->>H: setPassword(p2) + softEvictConnections()
    Note over SV,V: 24 h cap reached
    SV->>V: renew-self
    V-->>SV: 500 past the max TTL
    SV->>SV: drop token T1
    St->>SV: renewal refused: re-login now
    SV->>V: auth/cert/login
    V-->>SV: token T2, ttl 1h, max 24h
```

Open database connections are never affected by a rotation or a dropped token: PostgreSQL checks the password only at login, and the Vault token is used only to talk to Vault. A request that needs a connection while the token is being replaced still gets one.

## What the starter adds

| Situation | Spring Cloud Vault alone | With this starter |
| --- | --- | --- |
| Static role: scheduled rotation | Password read once at startup; new connections fail after the first rotation | Re-reads `static-creds/<role>` `ttl` + 2 s after each read, at least every 5 min, and pushes the new password into HikariCP |
| Static role: Vault a little late | — | `ttl` is 0 but the password hasn't changed yet: tries again after 2, 4, 8 s … |
| Static role: forced rotation | Same failure | A refused login (SQLState class `28`) re-reads Vault and retries that login once |
| Token renewal fails on a network error | Token **dropped** | Token **kept** and retried at the next renewal (it is still valid until its TTL runs out) |
| Renewed token too short (≤ `expiry-threshold`) | Dropped; login on the next Vault call | Dropped; **logs in again right away** |
| Renewal refused at the cap (`500 past the max TTL`) | Dropped; login on the next Vault call | Dropped; **logs in again right away** |
| Pool update | Not handled | `HikariConfigMXBean` username/password swap + `softEvictConnections()` |

Every change publishes a `DatabaseCredentialsRotatedEvent` (username, TTL, reason; never the password; `leaseId` is `null` for static roles).

## Package layout

```
com.byteoasis.vault.credential
├── VaultCredentialProperties                 vault.credential.* settings
├── token/                                    the Vault login token
│   ├── VaultTokenLifecycleWatcher            keep on network errors, log in again when dropped
│   └── TokenChangeListener                   callback after a new login
├── database/                                 shared by both modes
│   ├── DatabaseCredentialUpdater             apply new credentials to the pool
│   ├── HikariCredentialUpdater               default: Hikari setUsername/setPassword + softEvict
│   ├── DatabaseCredentialsRotatedEvent       published on every change
│   ├── staticrole/                           one user, password rotated by Vault
│   │   ├── StaticCredentialRefresher         re-read static-creds after each rotation
│   │   ├── StaticCredentials                 username, password, ttl
│   │   ├── RetryOnAuthFailureDataSource      refused login → re-read → retry once
│   │   └── StaticRoleHikariPostProcessor     puts the wrapper into Hikari
│   └── dynamic/                              a new user per lease
│       └── DatabaseCredentialRotator         rotate at max TTL and after a new login
└── autoconfigure/                            one configuration per concern
    ├── VaultCredentialAutoConfiguration      entry point, imports the four below
    ├── TokenConfiguration
    ├── StaticRoleConfiguration
    ├── DynamicRoleConfiguration
    ├── HikariConfiguration
    └── DatabaseRole                          static or dynamic? which path?
```

Only one of `staticrole` and `dynamic` is active in an app, chosen by `spring.cloud.vault.database.static-role` (or a `path` containing `/static-creds/`).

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

The starter brings `spring-cloud-starter-vault-config` and `spring-cloud-vault-config-databases` with it. Your app still needs a JDBC driver and `spring-boot-starter-jdbc` (or `-data-jpa`). Import the Spring Cloud BOM `2026.0.x` so the versions line up.

## Setup

### 1. The VM's client certificate

One leaf certificate per VM, signed by a CA that the Vault cert role trusts. Generate the key on the VM so it never leaves it.

| Property | Value |
| --- | --- |
| Basic constraints | `CA:FALSE` |
| Extended key usage | `clientAuth` (a server-only certificate is rejected) |
| Subject / SAN | the VM's FQDN, matching the role's `allowed_dns_sans` |
| Key | RSA 2048/3072 or ECDSA P-256 |
| Validity | 1 year or less, with a renewal reminder |

```bash
# check the files, and that key and certificate belong together
openssl x509 -in service-cert.pem -noout -subject -issuer -ext basicConstraints,extendedKeyUsage
openssl x509 -in service-cert.pem -noout -pubkey | openssl sha256
openssl pkey -in service-key.pem -pubout | openssl sha256          # must print the same

# bundle key, certificate and CA chain for Java
install -d -m 0750 -o root -g appuser /etc/myapp/vault
openssl pkcs12 -export -inkey service-key.pem -in service-cert.pem \
  -certfile ca-chain.pem -name vault-client -out /etc/myapp/vault/client.p12
chown root:appuser /etc/myapp/vault/client.p12 && chmod 0440 /etc/myapp/vault/client.p12
```

### 2. Vault

```bash
# certificate login: trust the CA, allow only the app's VMs, 1 h token capped at 24 h
vault write auth/cert/certs/app \
    certificate=@app-ca.pem \
    allowed_dns_sans="app01.example.internal,app02.example.internal" \
    token_policies=app \
    token_ttl=1h token_max_ttl=24h \
    token_bound_cidrs="10.0.0.11/32,10.0.0.12/32"

# static role: one existing user, password rotated every hour
vault write database/static-roles/app-static \
    db_name=app-postgres username=app_user rotation_period=1h \
    rotation_statements="ALTER USER \"{{name}}\" WITH PASSWORD '{{password}}';"
```

```hcl
# policy "app"
path "database/static-creds/app-static" { capabilities = ["read"] }
```

- `token_max_ttl` must be **larger** than `token_ttl`. If they are equal, the first renewal already fails.
- Never use `*` for the allowed names: with a company-wide CA, any machine with a certificate could log in.
- Configure the database connection with `sslmode=verify-full`: the new password travels inside the `ALTER USER` statement.

### 3. The app

```yaml
spring:
  config:
    import: vault://
  cloud:
    vault:
      uri: https://vault.example.internal:8200
      namespace: <namespace>                   # Vault Enterprise only
      authentication: CERT
      ssl:
        cert-auth-path: cert
        key-store: file:/etc/myapp/vault/client.p12
        key-store-password: ${VAULT_KEYSTORE_PASSWORD}   # from a root-only EnvironmentFile
        key-store-type: PKCS12
      session:
        lifecycle:
          enabled: true                        # required: renews the token
          refresh-before-expiry: 5s            # default
          expiry-threshold: 7s                 # default; keep it above refresh-before-expiry
      database:
        enabled: true
        static-role: true
        backend: database
        role: app-static
  datasource:
    url: jdbc:postgresql://db.example.internal:5432/appdb?sslmode=verify-full   # username/password come from Vault
    hikari:
      max-lifetime: 1800000                    # milliseconds (Hikari rejects "30m")
```

### 4. Test from the VM

```bash
curl --cert service-cert.pem --key service-key.pem \
  -H "X-Vault-Namespace: <namespace>" \
  -X POST -d '{"name":"app"}' https://vault.example.internal:8200/v1/auth/cert/login
```

| You see | It means |
| --- | --- |
| A token with `lease_duration: 3600` | Working |
| `invalid certificate or no client certificate supplied` | Vault doesn't trust the CA, or the VM's name isn't allowed |
| `client certificate must be supplied` | Something between the VM and Vault ends TLS |

## Settings

| Property | Default | Owner | What it does |
| --- | --- | --- | --- |
| `spring.cloud.vault.session.lifecycle.refresh-before-expiry` | `5s` | Spring Cloud Vault | Renew the token this long before it expires (`FixedTimeoutRefreshTrigger.nextExecution`: `ttl − 5 s`, at least 1 s) |
| `spring.cloud.vault.session.lifecycle.expiry-threshold` | `7s` | Spring Cloud Vault | Drop a renewed token whose TTL is this or less (`LifecycleAwareSessionManager.doRenew`) |
| `vault.credential.token.eager-relogin` | `true` | Starter | Log in again right away when Spring Vault drops the token (renewal too short, or refused) |
| `vault.credential.token.retain-on-io-error` | `true` | Starter | Keep the token when a renewal fails with a network error |
| `vault.credential.database.static-role.read-after-rotation` | `2s` | Starter | Re-read this long after `ttl` reaches 0; doubled while Vault is late |
| `vault.credential.database.static-role.max-check-interval` | `5m` | Starter | Never wait longer than this between reads |
| `vault.credential.database.static-role.retry-interval` | `30s` | Starter | Retry a read that failed (Vault unreachable) |
| `vault.credential.database.static-role.min-reread-interval` | `10s` | Starter | Rate limit for re-reads triggered by refused logins |
| `vault.credential.database.static-role.retry-on-auth-failure` | `true` | Starter | Wrap the pool's data source to re-read and retry once on SQLState class `28` |
| `vault.credential.database.path` | `${backend}/static-creds/${role}` | Starter | Override the read path; a path containing `/static-creds/` also selects static mode |

How the read delay is computed (`StaticCredentialRefresher.delayAfter`):

```java
if (credentials.ttl().isZero()) {
    next = readAfterRotation.multipliedBy(1L << Math.min(overdueReads, 16));   // 2 s, 4 s, 8 s …
} else {
    next = credentials.ttl().plus(readAfterRotation);                          // ttl + 2 s
}
return next.compareTo(maxCheckInterval) < 0 ? next : maxCheckInterval;         // at most 5 min
```

## Logs you will see

| Log | When | Normal? |
| --- | --- | --- |
| `Read static role 'database/static-creds/app-static' (user app_user); next read in …` | Startup and after each rotation | Yes |
| `Renewing token` | Every hour | Yes |
| `Cannot renew token: Status 500 … past the max TTL, cannot renew` | Once a day, at the 24 h cap | Yes, followed by `Vault token renewal refused; the token was dropped, re-authenticating now` and a certificate login |
| `Token TTL exceeded validity TTL threshold. Dropping token.` | At the cap, when Vault answers with a short TTL instead | Yes, followed by `re-authenticating now` |
| `Vault token renewal failed with a network error; keeping the token …` | Vault briefly unreachable | Yes, if it recovers before the token expires |
| Login errors such as `invalid certificate` | Certificate expired or name not allowed | **No**: renew the certificate or fix the role |

Set `logging.level.org.springframework.vault.authentication=DEBUG` to see the TTL values in the drop message.

## Lease or TTL

A **TTL** is a duration. A **lease** is Vault's record of something it lent out, with a `lease_id`, so it can be renewed or revoked. A static role has **no lease**: `static-creds/<role>` returns only `ttl`, the time until the next rotation, and there is nothing to renew or revoke. That is why Spring Cloud Vault's lease container can't follow a static role, and why this starter schedules its own re-read. The token is the one lease-like thing in this setup (renewed with `renew-self`; its `lease_id` is empty).

## Dynamic roles

With `spring.cloud.vault.database.static-role` unset or `false`, the starter works with a dynamic role: `creds/<role>` returns a new database user with a lease.

| Situation | Spring Cloud Vault alone | With this starter |
| --- | --- | --- |
| Lease renewal | Renewed until the role's `max_ttl` | Same |
| Lease at `max_ttl` | Nothing happens; the user expires and connections fail | Switches to a **rotating** secret and pushes new credentials into HikariCP |
| Token replaced by a new login | The lease still belongs to the old token, so Vault **revokes it** when that token dies | Credentials are **rotated under the new token** right away |

```yaml
spring:
  cloud:
    vault:
      config:
        lifecycle:
          enabled: true
          min-renewal: 30s
          expiry-threshold: 5m          # rotate 5 min before the lease dies
          lease-strategy: retain-on-error
      database:
        enabled: true
        backend: database
        role: app-rw
vault:
  credential:
    database:
      rotate-on-lease-expiry: true
      rotate-on-token-change: true
```

```bash
vault write database/roles/app-rw db_name=app-postgres default_ttl=1h max_ttl=24h \
  creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE app_rw;" \
  renew_statements="ALTER ROLE \"{{name}}\" VALID UNTIL '{{expiration}}';" \
  revocation_statements="REVOKE app_rw FROM \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";"
```

Dynamic users get only DML through the `app_rw` group role. Run schema migrations (and tools that create their own tables, such as Activiti with `database-schema-update`) with a persistent owner role, so `DROP ROLE` never hits object-ownership errors. On PostgreSQL 16+, run `GRANT app_rw TO vault_admin WITH ADMIN OPTION`.

## Extension points

- **`DatabaseCredentialUpdater`**: your own bean for several data sources or a non-Hikari pool. The default `HikariCredentialUpdater` updates the primary `DataSource`.
- **`TokenChangeListener`**: a callback after every new Vault login.
- **`DatabaseCredentialsRotatedEvent`**: an `@EventListener` hook for metrics and auditing.
- **`StaticCredentialRefresher#refreshNow(reason)`**: re-read a static role on demand.
- **`DatabaseCredentialRotator#rotateNow(reason)`**: rotate dynamic credentials on demand.

## Limitations

- One credential path (the primary data source). For several databases, provide your own `DatabaseCredentialUpdater`.
- The `spring.datasource.*` values in the `Environment` keep the startup credentials. Only the live pool is updated.
- Spring reads `client.p12` only at startup: after replacing the certificate, restart the app.

## Build

```bash
mvn verify    # JDK 21+; integration tests use Testcontainers (Vault, PostgreSQL)
```

Releases: create a GitHub release with tag `vX.Y.Z`. The `Publish` workflow then deploys to GitHub Packages.
