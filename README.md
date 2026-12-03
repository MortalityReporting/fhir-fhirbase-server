# fhir-fhirbase-server
This is a server module that configures and runs FHIR server. FHIR resource providers are instantiated in this server module. 

Authorization (SMART on FHIR), database connector driver, FHIR API routes, and other configurations are all implemented in here. 

This is a war file that can be executed within a Java application server such as Tomcat. 
## Installation
fhir-fhirbase jar file is required. Thus, this jar must first compiled and installed in the local maven library. 

Once fhir-fhirbase is installed, the following command can be executed in the fhir-fhirbase-server folder,

```
mvn clean install
```

This command will create war file in the target/ folder, which can be deployed in the java application server. 

If the server needs to be running in the local environment for such as testing, then the followin command will run this server using a Jetty server.

```
mvn jetty:run
```

## Database startup initialization

Spring initializes the FHIRbase database before the FHIR resource providers use it. The startup initializer first waits for PostgreSQL with a raw JDBC `SELECT 1`; Hikari is configured to keep the datasource available while this wait occurs. Configure the connection with `JDBC_URL`, `JDBC_USERNAME`, `JDBC_PASSWORD`, and `JDBC_POOLSIZE` (the corresponding `jdbc.*` properties in `application.properties`). If the PostgreSQL server is reachable but the database named in `JDBC_URL` does not exist, the initializer connects to the maintenance `postgres` database, creates the target database, and then provisions it.

For an empty database, initialization runs these resources in order, in one transaction:

1. `schema.sql`
2. `functions.sql`
3. `data.sql`

A complete existing FHIRbase database is left unchanged: startup does not reseed or replace existing data. If the expected tables exist but required functions are missing, startup applies `functions.sql` only and preserves the tables and data. Other incomplete or incompatible database states fail startup; initialization and validation errors are rolled back.

Concurrent server starts coordinate with a PostgreSQL session-level advisory lock. One initializer provisions the database while the others wait for the lock, then re-check the database and continue without duplicating seed data. If PostgreSQL is still unavailable when the initial readiness window expires, the server continues retrying in its startup path instead of permanently failing the web context. The readiness and recovery waits use these settings (with the shown defaults):

`max-wait-ms` is the initial readiness window, not a total retry limit. If that window expires, retries continue indefinitely with exponential backoff, starting at `post-timeout-retry-delay-ms` and capped at `max-wait-ms`, until PostgreSQL becomes usable or the server process is stopped. The web context becomes ready after a successful connection and database initialization.

| Property | Environment variable | Default |
| --- | --- | ---: |
| `fhirbase.startup.max-wait-ms` | `FHIRBASE_STARTUP_MAX_WAIT_MS` | `60000` |
| `fhirbase.startup.retry-delay-ms` | `FHIRBASE_STARTUP_RETRY_DELAY_MS` | `2000` |
| `fhirbase.startup.connect-timeout-seconds` | `FHIRBASE_STARTUP_CONNECT_TIMEOUT_SECONDS` | `5` |
| `fhirbase.startup.post-timeout-retry-delay-ms` | `FHIRBASE_STARTUP_POST_TIMEOUT_RETRY_DELAY_MS` | `2000` |

Run the PostgreSQL/Testcontainers integration coverage explicitly from `fhir-fhirbase-server` with:

```sh
mvn verify -Ppostgres-integration-tests
```

Docker is required for that profile. To explicitly skip it when Docker is unavailable, use `-Dfhirbase.integration.skip=true`.

We also provide all-in-one repository for this fhirbase based FHIR server. There, you can find more step-by-step instruction on how to deploy stable versiono of FHIR server.  
