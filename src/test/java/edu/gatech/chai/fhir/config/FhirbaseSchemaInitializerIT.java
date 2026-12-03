/*
 * Copyright (c) 2026 Georgia Tech Research Institute
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package edu.gatech.chai.fhir.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

import org.apache.commons.dbcp2.BasicDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * PostgreSQL integration coverage for the startup database provisioning path.
 *
 * <p>Run with {@code mvn verify -Ppostgres-integration-tests}. The test is
 * intentionally an IT so a normal Maven test run does not need Docker. To
 * explicitly skip this profile when Docker is unavailable, pass
 * {@code -Dfhirbase.integration.skip=true}; otherwise Docker startup failures
 * fail the integration-test build.</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FhirbaseSchemaInitializerIT {

    private static final int POSTGRES_PORT = 5432;
    private static final String DATABASE = "fhirbase_test";
    private static final String MISSING_DATABASE = "fhirbase missing it";
    private static final String MISSING_DATABASE_URL_NAME = "fhirbase%20missing%20it";
    private static final String USERNAME = "postgres";
    private static final String PASSWORD = "postgres";
    private static final String SEEDED_PATIENT_ID = "patient-f42439b4d159714c7fc4ec0c";
    private static final String PRESERVED_PATIENT_ID = "patient-initializer-integration";
    private static final String FAILURE_FUNCTION = "fhirbase_test_fail_on_patient_insert";
    private static final String FAILURE_TRIGGER = "fhirbase_test_install_patient_insert_failure";
    private static final String FAILURE_ROW_TRIGGER = "fhirbase_test_fail_on_patient_insert";
    private static final String CONCURRENT_INITIALIZER_APPLICATION_NAME = "fhirbase-concurrent-it";

    private final GenericContainer<?> postgres = new GenericContainer<>("postgres:18.6")
            .withEnv("POSTGRES_DB", DATABASE)
            .withEnv("POSTGRES_USER", USERNAME)
            .withEnv("POSTGRES_PASSWORD", PASSWORD)
            .withExposedPorts(POSTGRES_PORT)
            .waitingFor(Wait.forListeningPort())
            .withStartupTimeout(Duration.ofMinutes(3));

    private DataSource applicationDataSource;
    private String jdbcUrl;
    private String startupSkipReason;

    @BeforeAll
    void startPostgres() {
        if (Boolean.getBoolean("fhirbase.integration.skip")) {
            startupSkipReason = "PostgreSQL integration tests explicitly skipped with "
                    + "-Dfhirbase.integration.skip=true";
            return;
        }
        postgres.start();

        jdbcUrl = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(POSTGRES_PORT)
                + "/" + DATABASE;
        BasicDataSource dataSource = new BasicDataSource();
        dataSource.setUrl(jdbcUrl);
        dataSource.setUsername(USERNAME);
        dataSource.setPassword(PASSWORD);
        applicationDataSource = dataSource;
    }

    @AfterAll
    void stopPostgres() throws SQLException {
        if (applicationDataSource instanceof BasicDataSource dataSource) {
            dataSource.close();
        }
        if (postgres.isRunning()) {
            postgres.stop();
        }
    }

    @BeforeEach
    void resetDatabase() throws SQLException {
        Assumptions.assumeTrue(startupSkipReason == null, startupSkipReason);
        try (Connection connection = openConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
            statement.execute("DROP EXTENSION IF EXISTS pgcrypto CASCADE");
        }
    }

    @Test
    void initializesSchemaFunctionsAndSeedData() throws SQLException {
        newInitializer().initialize();

        assertEquals(295, scalarInt("SELECT count(*) FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')"),
                "schema.sql should create all FHIRbase tables");
        assertTrue(scalarBoolean("SELECT to_regprocedure('public.fhirbase_create(jsonb)') IS NOT NULL"),
                "functions.sql should create the FHIRbase create function");
        assertTrue(scalarBoolean("SELECT to_regprocedure('public.fhirbase_read(text, text)') IS NOT NULL"),
                "functions.sql should create the FHIRbase read function");
        assertTrue(scalarBoolean("SELECT to_regclass('public.transaction_id_seq') IS NOT NULL"),
                "schema.sql should create the transaction sequence");

        assertEquals(7, scalarInt("SELECT count(*) FROM public.patient"),
                "data.sql should load the seven seed patients");
        assertEquals(8, scalarInt("SELECT count(*) FROM public.bundle"),
                "data.sql should load the seed bundles");
        assertEquals("Patient", scalarString("SELECT resource_type FROM public.patient WHERE id = '"
                + SEEDED_PATIENT_ID + "'"));
        assertEquals(SEEDED_PATIENT_ID,
                scalarString("SELECT resource->>'id' FROM public.patient WHERE id = '" + SEEDED_PATIENT_ID + "'"));
    }

    @Test
    void createsMissingDatabaseBeforeProvisioning() throws Exception {
        String missingDatabaseJdbcUrl = simpleJdbcUrl(MISSING_DATABASE_URL_NAME);
        dropDatabaseIfExists(MISSING_DATABASE);

        try {
            new FhirbaseSchemaInitializer(applicationDataSource, missingDatabaseJdbcUrl, USERNAME, PASSWORD,
                    30_000, 50, 5).initialize();

            assertEquals(7, scalarInt(missingDatabaseJdbcUrl, "SELECT count(*) FROM public.patient"),
                    "a missing database should be created and seeded during startup");
            assertEquals(8, scalarInt(missingDatabaseJdbcUrl, "SELECT count(*) FROM public.bundle"),
                    "the newly created database should receive the complete seed dataset");
        } finally {
            dropDatabaseIfExists(MISSING_DATABASE);
        }
    }

    @Test
    void concurrentlyCreatesMissingDatabaseBeforeProvisioning() throws Exception {
        String missingDatabaseJdbcUrl = simpleJdbcUrl(MISSING_DATABASE_URL_NAME);
        dropDatabaseIfExists(MISSING_DATABASE);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<?> first = submitInitializer(executor, ready, start, missingDatabaseJdbcUrl);
        Future<?> second = submitInitializer(executor, ready, start, missingDatabaseJdbcUrl);

        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS),
                    "both missing-database initializer tasks should be ready before the concurrent start");
            start.countDown();
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);

            assertEquals(7, scalarInt(missingDatabaseJdbcUrl, "SELECT count(*) FROM public.patient"),
                    "concurrent database creation should load the seed patients exactly once");
            assertEquals(8, scalarInt(missingDatabaseJdbcUrl, "SELECT count(*) FROM public.bundle"),
                    "concurrent database creation should load the seed bundles exactly once");
        } finally {
            first.cancel(true);
            second.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS),
                    "missing-database initializer executor should terminate after the test");
            dropDatabaseIfExists(MISSING_DATABASE);
        }
    }

    @Test
    void pgcryptoOnlyDatabaseIsTreatedAsEmpty() throws SQLException {
        try (Connection connection = openConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE EXTENSION IF NOT EXISTS pgcrypto");
        }

        newInitializer().initialize();

        assertEquals(7, scalarInt("SELECT count(*) FROM public.patient"),
                "an unrelated pgcrypto extension must not prevent FHIRbase provisioning");
    }

    @Test
    void restartIsNoOpAndPreservesInsertedPatient() throws SQLException {
        newInitializer().initialize();
        insertPatient(PRESERVED_PATIENT_ID);
        int patientCountBeforeRestart = scalarInt("SELECT count(*) FROM public.patient");

        // Construct a new initializer to model a server restart.
        newInitializer().initialize();

        assertEquals(patientCountBeforeRestart, scalarInt("SELECT count(*) FROM public.patient"),
                "a complete database must not be reseeded on restart");
        assertEquals("Patient", scalarString("SELECT resource_type FROM public.patient WHERE id = '"
                + PRESERVED_PATIENT_ID + "'"));
        assertEquals(PRESERVED_PATIENT_ID,
                scalarString("SELECT resource->>'id' FROM public.patient WHERE id = '"
                        + PRESERVED_PATIENT_ID + "'"));
    }

    @Test
    void concurrentlyInitializesEmptyDatabaseWithAdvisoryLock() throws Exception {
        Connection lockConnection = openConnection();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        boolean lockAcquired = false;
        try {
            try (PreparedStatement statement = lockConnection.prepareStatement(
                    "SELECT pg_advisory_lock(?)")) {
                statement.setLong(1, FhirbaseSchemaInitializer.ADVISORY_LOCK_KEY);
                statement.executeQuery().close();
                lockAcquired = true;
            }

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            String concurrentJdbcUrl = jdbcUrl + "?ApplicationName=" + CONCURRENT_INITIALIZER_APPLICATION_NAME;
            Future<?> first = submitInitializer(executor, ready, start, concurrentJdbcUrl);
            Future<?> second = submitInitializer(executor, ready, start, concurrentJdbcUrl);

            assertTrue(ready.await(5, TimeUnit.SECONDS),
                    "both initializer tasks should be ready before the concurrent start");
            start.countDown();
            awaitInitializerConnections(2);

            // The external session holds the exact lock used by the initializer.
            // This makes the test fail if initialization ignores the advisory lock,
            // while still allowing both initializer instances to race after release.
            assertEquals(0, scalarInt("SELECT count(*) FROM pg_class c "
                    + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')"),
                    "initialization must not begin while the FHIRbase advisory lock is held");

            try (PreparedStatement statement = lockConnection.prepareStatement(
                    "SELECT pg_advisory_unlock(?)")) {
                statement.setLong(1, FhirbaseSchemaInitializer.ADVISORY_LOCK_KEY);
                try (ResultSet result = statement.executeQuery()) {
                    assertTrue(result.next() && result.getBoolean(1),
                            "the advisory lock should be released");
                }
                lockAcquired = false;
            }

            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);

            assertEquals(295, scalarInt("SELECT count(*) FROM pg_class c "
                    + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')"),
                    "concurrent initialization should create the complete table set");
            assertTrue(scalarBoolean("SELECT to_regprocedure('public.fhirbase_create(jsonb)') IS NOT NULL"),
                    "concurrent initialization should create FHIRbase functions");
            assertTrue(scalarBoolean("SELECT to_regprocedure('public.fhirbase_read(text, text)') IS NOT NULL"),
                    "concurrent initialization should create FHIRbase functions");
            assertTrue(scalarBoolean("SELECT to_regclass('public.transaction_id_seq') IS NOT NULL"),
                    "concurrent initialization should create the transaction sequence");
            assertEquals(7, scalarInt("SELECT count(*) FROM public.patient"),
                    "the seed patients must be loaded exactly once");
            assertEquals(8, scalarInt("SELECT count(*) FROM public.bundle"),
                    "the seed bundles must be loaded exactly once");
            assertEquals(1, scalarInt("SELECT count(*) FROM public.patient WHERE id = '"
                    + SEEDED_PATIENT_ID + "'"),
                    "the concurrent initializers must not duplicate the seeded patient");
        } finally {
            if (lockAcquired) {
                try (PreparedStatement statement = lockConnection.prepareStatement(
                        "SELECT pg_advisory_unlock(?)")) {
                        statement.setLong(1, FhirbaseSchemaInitializer.ADVISORY_LOCK_KEY);
                    statement.executeQuery().close();
                }
            }
            lockConnection.close();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS),
                    "initializer executor should terminate after the test");
        }
    }

    private Future<?> submitInitializer(ExecutorService executor, CountDownLatch ready,
            CountDownLatch start, String initializerJdbcUrl) {
        return executor.submit(() -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS), "concurrent initializer start was signalled");
            newInitializer(initializerJdbcUrl).initialize();
            return null;
        });
    }

    private void awaitInitializerConnections(int expected) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        long stableSince = 0;
        while (Duration.ofNanos(deadline - System.nanoTime()).toMillis() > 0) {
            long now = System.nanoTime();
            int connections = scalarInt("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE application_name = '" + CONCURRENT_INITIALIZER_APPLICATION_NAME + "'");
            if (connections >= expected) {
                if (stableSince == 0) {
                    stableSince = now;
                } else if (now - stableSince >= Duration.ofMillis(100).toNanos()) {
                    return;
                }
            } else {
                stableSince = 0;
            }
            Thread.sleep(10);
        }
        assertEquals(expected, scalarInt("SELECT count(*) FROM pg_stat_activity "
                + "WHERE application_name = '" + CONCURRENT_INITIALIZER_APPLICATION_NAME + "'"),
                "both initializer provisioning sessions should remain connected while waiting for the lock");
    }

    @Test
    void repairsMissingFunctionWithoutChangingSeedData() throws SQLException {
        newInitializer().initialize();
        int patientCountBeforeRepair = scalarInt("SELECT count(*) FROM public.patient");

        try (Connection connection = openConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP FUNCTION public.fhirbase_read(text, text)");
        }
        assertFalse(scalarBoolean("SELECT to_regprocedure('public.fhirbase_read(text, text)') IS NOT NULL"));

        newInitializer().initialize();

        assertTrue(scalarBoolean("SELECT to_regprocedure('public.fhirbase_read(text, text)') IS NOT NULL"),
                "initializer should repair missing functions without rebuilding tables");
        assertEquals(patientCountBeforeRepair, scalarInt("SELECT count(*) FROM public.patient"),
                "functions-only repair must not rerun seed data");
        assertNotNull(scalarString("SELECT resource->>'id' FROM public.patient WHERE id = '"
                + SEEDED_PATIENT_ID + "'"));
    }

    @Test
    void continuesReadinessRetriesAfterInitialTimeout() throws Exception {
        String unreachableJdbcUrl = "jdbc:postgresql://127.0.0.1:1/" + DATABASE;
        FhirbaseSchemaInitializer initializer = new FhirbaseSchemaInitializer(applicationDataSource,
                unreachableJdbcUrl, USERNAME, PASSWORD, 150, 25, 1, 1_000);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> future = executor.submit(initializer::initialize);

        try {
            assertThrows(TimeoutException.class, () -> future.get(500, TimeUnit.MILLISECONDS),
                    "readiness timeout must transition to continued recovery retries");
        } finally {
            future.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS),
                    "readiness retry executor should terminate when interrupted");
        }
    }

    @Test
    void recoversWhenDatabaseBecomesAvailableAfterInitialTimeout() throws Exception {
        String containerId = postgres.getContainerId();
        var dockerClient = DockerClientFactory.instance().client();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> future = null;
        boolean paused = false;
        try {
            dockerClient.pauseContainerCmd(containerId).exec();
            paused = true;

            FhirbaseSchemaInitializer initializer = new FhirbaseSchemaInitializer(applicationDataSource,
                    jdbcUrl, USERNAME, PASSWORD, 150, 25, 1, 1_000);
            Future<?> initializerFuture = executor.submit(initializer::initialize);
            future = initializerFuture;

            assertThrows(TimeoutException.class, () -> initializerFuture.get(500, TimeUnit.MILLISECONDS),
                    "initializer should still be waiting after the initial readiness window expires");

            dockerClient.unpauseContainerCmd(containerId).exec();
            paused = false;
            initializerFuture.get(30, TimeUnit.SECONDS);

            assertEquals(7, scalarInt("SELECT count(*) FROM public.patient"),
                    "the initializer should provision the database after PostgreSQL returns");
            assertEquals(8, scalarInt("SELECT count(*) FROM public.bundle"),
                    "late readiness recovery should still load the complete seed dataset");
        } finally {
            if (paused) {
                dockerClient.unpauseContainerCmd(containerId).exec();
            }
            if (future != null) {
                future.cancel(true);
            }
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS),
                    "late-readiness executor should terminate after the test");
        }
    }

    @Test
    void rollsBackAllSchemaObjectsWhenInitializationScriptFails() throws SQLException {
        try {
            installPatientInsertFailureTrigger();
            IllegalStateException exception = assertThrows(IllegalStateException.class,
                    () -> newInitializer().initialize());

            assertEquals("FHIRbase database initialization failed", exception.getMessage());
            SQLException scriptFailure = assertInstanceOf(SQLException.class, exception.getCause(),
                    "the script failure should preserve the PostgreSQL SQLException cause");
            assertEquals("P0001", scriptFailure.getSQLState(),
                    "the deterministic PL/pgSQL failure should retain its SQLSTATE");
            assertTrue(scriptFailure.getMessage().contains("intentional FHIRbase initialization failure"),
                    "the script failure should retain its explicit marker");

            assertEquals(0, scalarInt("SELECT count(*) FROM pg_class c "
                    + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')"),
                    "a failed empty-database initialization must leave no tables behind");
            assertFalse(scalarBoolean("SELECT to_regclass('public.transaction_id_seq') IS NOT NULL"),
                    "the transaction sequence must be rolled back");
            assertFalse(scalarBoolean("SELECT to_regtype('public.resource_status') IS NOT NULL"),
                    "the resource status type must be rolled back");
            assertFalse(scalarBoolean("SELECT to_regtype('public._resource') IS NOT NULL"),
                    "the resource composite type must be rolled back");
            assertFalse(scalarBoolean("SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'pgcrypto')"),
                    "the pgcrypto extension must be rolled back");
            assertEquals(0, scalarInt("SELECT count(*) FROM pg_proc p "
                    + "JOIN pg_namespace n ON n.oid = p.pronamespace "
                    + "WHERE n.nspname = 'public' AND p.proname IN "
                    + "('_fhirbase_to_resource', 'fhirbase_create', 'fhirbase_delete', "
                    + "'fhirbase_genid', 'fhirbase_read', 'fhirbase_update')"),
                    "functions from functions.sql must be rolled back");
        } finally {
            removePatientInsertFailureTrigger();
        }
    }

    private void installPatientInsertFailureTrigger() throws SQLException {
        try (Connection connection = openConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE FUNCTION public." + FAILURE_FUNCTION + "() RETURNS trigger "
                    + "LANGUAGE plpgsql AS $$ BEGIN "
                    + "RAISE EXCEPTION 'intentional FHIRbase initialization failure'; "
                    + "END; $$");
            statement.execute("CREATE FUNCTION public." + FAILURE_TRIGGER + "() RETURNS event_trigger "
                    + "LANGUAGE plpgsql AS $$ BEGIN "
                    + "IF to_regclass('public.patient') IS NOT NULL AND NOT EXISTS "
                    + "(SELECT 1 FROM pg_trigger WHERE tgname = '" + FAILURE_ROW_TRIGGER + "') THEN "
                    + "EXECUTE 'CREATE TRIGGER " + FAILURE_ROW_TRIGGER + " BEFORE INSERT ON public.patient "
                    + "FOR EACH ROW EXECUTE FUNCTION public." + FAILURE_FUNCTION + "()'; "
                    + "END IF; "
                    + "END; $$");
            statement.execute("CREATE EVENT TRIGGER " + FAILURE_TRIGGER
                    + " ON ddl_command_end WHEN TAG IN ('CREATE TABLE') "
                    + "EXECUTE FUNCTION public." + FAILURE_TRIGGER + "()");
        }
    }

    private void removePatientInsertFailureTrigger() throws SQLException {
        try (Connection connection = openConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP EVENT TRIGGER IF EXISTS " + FAILURE_TRIGGER);
            statement.execute("DO $$ BEGIN "
                    + "IF to_regclass('public.patient') IS NOT NULL THEN "
                    + "EXECUTE 'DROP TRIGGER IF EXISTS " + FAILURE_ROW_TRIGGER + " ON public.patient'; "
                    + "END IF; END $$");
            statement.execute("DROP FUNCTION IF EXISTS public." + FAILURE_TRIGGER + "()");
            statement.execute("DROP FUNCTION IF EXISTS public." + FAILURE_FUNCTION + "()");
        }
    }

    private FhirbaseSchemaInitializer newInitializer() {
        return newInitializer(jdbcUrl);
    }

    private FhirbaseSchemaInitializer newInitializer(String initializerJdbcUrl) {
        return new FhirbaseSchemaInitializer(applicationDataSource, initializerJdbcUrl, USERNAME, PASSWORD,
                30_000, 50, 5);
    }

    private void insertPatient(String id) throws SQLException {
        String resource = "{\"resourceType\":\"Patient\",\"id\":\"" + id
                + "\",\"active\":true}";
        try (Connection connection = openConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT public.fhirbase_create(?::jsonb)")) {
            statement.setString(1, resource);
            statement.executeQuery().close();
        }
    }

    private Connection openConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl, USERNAME, PASSWORD);
    }

    private String simpleJdbcUrl(String databaseUrlName) {
        return "jdbc:postgresql:" + databaseUrlName + "?host=" + postgres.getHost()
                + "&port=" + postgres.getMappedPort(POSTGRES_PORT);
    }

    private int scalarInt(String sql) throws SQLException {
        return scalarInt(jdbcUrl, sql);
    }

    private int scalarInt(String targetJdbcUrl, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(targetJdbcUrl, USERNAME, PASSWORD);
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next(), "Expected a scalar result for: " + sql);
            return result.getInt(1);
        }
    }

    private void dropDatabaseIfExists(String databaseName) throws SQLException {
        String maintenanceJdbcUrl = jdbcUrl.replace("/" + DATABASE, "/postgres");
        try (Connection connection = DriverManager.getConnection(maintenanceJdbcUrl, USERNAME, PASSWORD);
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("DROP DATABASE IF EXISTS \""
                    + databaseName.replace("\"", "\"\"") + "\"");
        }
    }

    private boolean scalarBoolean(String sql) throws SQLException {
        try (Connection connection = openConnection(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next(), "Expected a scalar result for: " + sql);
            return result.getBoolean(1);
        }
    }

    private String scalarString(String sql) throws SQLException {
        try (Connection connection = openConnection(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next(), "Expected a scalar result for: " + sql);
            return result.getString(1);
        }
    }
}
