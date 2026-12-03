/*
 * Copyright (c) 2019 Georgia Tech Research Institute
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package edu.gatech.chai.fhir.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.postgresql.Driver;
import org.postgresql.PGProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the PostgreSQL database usable before any FHIR resource provider is
 * created.  The SQL files are PostgreSQL dumps and are deliberately sent as
 * complete simple-query strings; splitting them on semicolons would corrupt
 * their dollar-quoted function bodies.
 */
public final class FhirbaseSchemaInitializer {

    private static final Logger LOG = LoggerFactory.getLogger(FhirbaseSchemaInitializer.class);
    private static final String SCHEMA_RESOURCE = "/sql/schema.sql";
    private static final String FUNCTIONS_RESOURCE = "/sql/functions.sql";
    private static final String DATA_RESOURCE = "/sql/data.sql";
    private static final long DEFAULT_POST_TIMEOUT_RETRY_DELAY_MILLIS = 2_000;
    private static final String DATABASE_NOT_FOUND_SQL_STATE = "3D000";
    private static final String DATABASE_ALREADY_EXISTS_SQL_STATE = "42P04";
    private static final String UNIQUE_VIOLATION_SQL_STATE = "23505";
    // Package-private so integration tests can coordinate an externally held
    // lock without duplicating this value.
    static final long ADVISORY_LOCK_KEY = 0x4648495242415345L;

    private static final Pattern TABLE_DECLARATION = Pattern.compile(
            "(?m)^CREATE TABLE public\\.(\\\"[^\\\"]+\\\"|[A-Za-z0-9_]+)\\s*\\(");
    private static final List<String> REQUIRED_FUNCTIONS = List.of(
            "public._fhirbase_to_resource(public._resource)",
            "public.fhirbase_create(jsonb)",
            "public.fhirbase_create(jsonb, bigint)",
            "public.fhirbase_delete(text, text)",
            "public.fhirbase_delete(text, text, bigint)",
            "public.fhirbase_genid()",
            "public.fhirbase_read(text, text)",
            "public.fhirbase_update(jsonb)",
            "public.fhirbase_update(jsonb, bigint)");

    private final DataSource applicationDataSource;
    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final long maxWaitMillis;
    private final long retryDelayMillis;
    private final int connectTimeoutSeconds;
    private final long postTimeoutRetryDelayMillis;
    private final Set<String> expectedTables;

    public FhirbaseSchemaInitializer(DataSource applicationDataSource, String jdbcUrl,
            String username, String password, long maxWaitMillis, long retryDelayMillis,
            int connectTimeoutSeconds) {
        this(applicationDataSource, jdbcUrl, username, password, maxWaitMillis, retryDelayMillis,
                connectTimeoutSeconds, DEFAULT_POST_TIMEOUT_RETRY_DELAY_MILLIS);
    }

    public FhirbaseSchemaInitializer(DataSource applicationDataSource, String jdbcUrl,
            String username, String password, long maxWaitMillis, long retryDelayMillis,
            int connectTimeoutSeconds, long postTimeoutRetryDelayMillis) {
        this.applicationDataSource = applicationDataSource;
        this.jdbcUrl = requireValue(jdbcUrl, "jdbc.url");
        this.username = requireValue(username, "jdbc.username");
        this.password = password;
        this.maxWaitMillis = positive(maxWaitMillis, "maxWaitMillis");
        this.retryDelayMillis = positive(retryDelayMillis, "retryDelayMillis");
        this.connectTimeoutSeconds = positive(connectTimeoutSeconds, "connectTimeoutSeconds");
        this.postTimeoutRetryDelayMillis = positive(postTimeoutRetryDelayMillis, "postTimeoutRetryDelayMillis");
        this.expectedTables = loadExpectedTables();
    }

    /** Invoked by Spring after the datasource bean has been created. */
    public void initialize() {
        // Keep the dependency explicit.  The initializer uses raw JDBC below so
        // that Hikari's normal 30-second connection timeout cannot multiply each
        // startup retry, but the application pool must still exist first.
        if (applicationDataSource == null) {
            throw new IllegalStateException("The application datasource was not configured");
        }

        LOG.info("Waiting for the FHIRbase PostgreSQL database to become ready");
        waitForDatabase();
        LOG.info("FHIRbase PostgreSQL connection is ready; verifying database objects");

        try (Connection connection = openConnection(connectTimeoutSeconds)) {
            provision(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("FHIRbase database initialization failed", e);
        }
    }

    private void waitForDatabase() {
        long deadline = System.nanoTime() + Duration.ofMillis(maxWaitMillis).toNanos();
        int attempt = 0;
        boolean initialWaitExpired = false;
        long recoveryRetryDelayMillis = Math.min(postTimeoutRetryDelayMillis, maxWaitMillis);

        // pgJDBC accepts connectTimeout in whole seconds. Do not begin an
        // attempt when less than one second remains, otherwise the final
        // connection attempt could outlive the configured startup deadline.
        // Once that initial window expires, keep the process alive and retry
        // with exponential backoff rather than failing the web context. The
        // recovery interval is capped at the startup timeout value.
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Interrupted while waiting for the database");
            }
            if (!initialWaitExpired) {
                long remaining = remainingMillis(deadline);
                if (remaining < 1_000) {
                    initialWaitExpired = true;
                    LOG.warn("Database was not ready within {} ms; continuing readiness retries with backoff "
                            + "starting at {} ms and capped at {} ms",
                            maxWaitMillis, recoveryRetryDelayMillis, maxWaitMillis);
                    sleep(recoveryRetryDelayMillis);
                    recoveryRetryDelayMillis = nextRetryDelay(recoveryRetryDelayMillis);
                    continue;
                }

                attempt++;
                int attemptTimeout = (int) Math.min(connectTimeoutSeconds, remaining / 1_000);
                if (tryDatabaseConnection(attempt, attemptTimeout)) {
                    return;
                }

                long remainingAfterAttempt = remainingMillis(deadline);
                if (remainingAfterAttempt > 0) {
                    sleep(Math.min(retryDelayMillis, remainingAfterAttempt));
                }
            } else {
                attempt++;
                if (tryDatabaseConnection(attempt, connectTimeoutSeconds)) {
                    return;
                }
                sleep(recoveryRetryDelayMillis);
                recoveryRetryDelayMillis = nextRetryDelay(recoveryRetryDelayMillis);
            }
        }
    }

    private long nextRetryDelay(long currentDelayMillis) {
        if (currentDelayMillis >= maxWaitMillis) {
            return maxWaitMillis;
        }
        return currentDelayMillis > maxWaitMillis / 2
                ? maxWaitMillis
                : currentDelayMillis * 2;
    }

    private boolean tryDatabaseConnection(int attempt, int attemptTimeout) {
        try (Connection connection = openConnection(attemptTimeout);
                Statement statement = connection.createStatement();
                ResultSet ignored = statement.executeQuery("SELECT 1")) {
            if (ignored.next()) {
                LOG.info("Database became ready after {} attempt(s)", attempt);
                return true;
            }
            LOG.info("Database is not ready yet (attempt {}): readiness query returned no rows", attempt);
        } catch (SQLException e) {
            if (DATABASE_NOT_FOUND_SQL_STATE.equals(e.getSQLState())) {
                createDatabaseIfMissing();
            }
            LOG.info("Database is not ready yet (attempt {}): {}", attempt, e.getMessage());
        }
        return false;
    }

    private void createDatabaseIfMissing() {
        Properties parsedUrl = Driver.parseURL(jdbcUrl, new Properties());
        String databaseName = parsedUrl == null
                ? null
                : parsedUrl.getProperty(PGProperty.PG_DBNAME.getName());
        String maintenanceUrl = maintenanceDatabaseUrl();
        if (databaseName == null || databaseName.isEmpty() || maintenanceUrl == null) {
            throw new IllegalStateException(
                    "Cannot create the missing database because the PostgreSQL JDBC URL format is unsupported");
        }

        String quotedDatabaseName = "\"" + databaseName.replace("\"", "\"\"") + "\"";

        try (Connection connection = DriverManager.getConnection(
                withConnectionOptions(maintenanceUrl, connectTimeoutSeconds), username, password);
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE DATABASE " + quotedDatabaseName);
            LOG.info("Created missing PostgreSQL database {}", databaseName);
        } catch (SQLException e) {
            if (databaseAlreadyExists(e)) {
                LOG.info("PostgreSQL database {} was created by another initializer", databaseName);
            } else {
                throw new IllegalStateException("Could not create missing PostgreSQL database " + databaseName, e);
            }
        }
    }

    private boolean databaseAlreadyExists(SQLException exception) {
        return DATABASE_ALREADY_EXISTS_SQL_STATE.equals(exception.getSQLState())
                || (UNIQUE_VIOLATION_SQL_STATE.equals(exception.getSQLState())
                        && exception.getMessage() != null
                        && exception.getMessage().contains("pg_database_datname_index"));
    }

    private String maintenanceDatabaseUrl() {
        String prefix = "jdbc:postgresql:";
        if (!jdbcUrl.startsWith(prefix)) {
            return null;
        }

        String remainder = jdbcUrl.substring(prefix.length());
        if (remainder.startsWith("//")) {
            int hostEnd = remainder.indexOf('/', 2);
            if (hostEnd < 0 || hostEnd == remainder.length() - 1) {
                return null;
            }
            int queryStart = remainder.indexOf('?', hostEnd);
            int databaseEnd = queryStart < 0 ? remainder.length() : queryStart;
            if (databaseEnd <= hostEnd + 1) {
                return null;
            }
            return jdbcUrl.substring(0, prefix.length() + hostEnd + 1) + "postgres"
                    + jdbcUrl.substring(prefix.length() + databaseEnd);
        }

        int queryStart = remainder.indexOf('?');
        int databaseEnd = queryStart < 0 ? remainder.length() : queryStart;
        if (databaseEnd == 0) {
            return null;
        }
        return prefix + "postgres" + jdbcUrl.substring(prefix.length() + databaseEnd);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the database", e);
        }
    }

    private void provision(Connection connection) throws SQLException {
        boolean lockAcquired = false;
        boolean transactionStarted = false;
        try {
            // A session-level lock is used because the connection remains the
            // same for classification, script execution, and validation.
            long lockDeadline = System.nanoTime() + Duration.ofMillis(maxWaitMillis).toNanos();
            while (true) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT pg_try_advisory_lock(?)")) {
                    statement.setLong(1, ADVISORY_LOCK_KEY);
                    try (ResultSet result = statement.executeQuery()) {
                        if (result.next() && result.getBoolean(1)) {
                            lockAcquired = true;
                            break;
                        }
                    }
                }
                long remaining = remainingMillis(lockDeadline);
                if (remaining <= 0) {
                    throw new SQLException("Timed out waiting for the FHIRbase initialization lock");
                }
                try {
                    Thread.sleep(Math.min(retryDelayMillis, remaining));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Interrupted while waiting for the FHIRbase initialization lock", e);
                }
            }

            DatabaseState state = classify(connection);
            connection.setAutoCommit(false);
            transactionStarted = true;

            switch (state) {
            case EMPTY:
                LOG.info("Empty FHIRbase database detected; applying schema, functions, and initial data");
                executeScript(connection, SCHEMA_RESOURCE);
                executeScript(connection, FUNCTIONS_RESOURCE);
                executeScript(connection, DATA_RESOURCE);
                break;
            case TABLES_WITHOUT_FUNCTIONS:
                LOG.info("FHIRbase tables detected without required functions; applying functions only");
                executeScript(connection, FUNCTIONS_RESOURCE);
                break;
            case COMPLETE:
                LOG.info("FHIRbase schema, functions, and tables are already available; no initialization needed");
                break;
            case INCOMPATIBLE:
                throw new SQLException("Database contains an incomplete or incompatible FHIRbase installation");
            default:
                throw new SQLException("Unknown FHIRbase database state: " + state);
            }

            if (state != DatabaseState.INCOMPATIBLE && !isComplete(connection)) {
                throw new SQLException("FHIRbase validation failed after initialization");
            }
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            if (transactionStarted) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
            }
            throw e;
        } finally {
            if (transactionStarted) {
                try {
                    connection.setAutoCommit(true);
                } catch (SQLException e) {
                    LOG.warn("Could not restore autocommit before closing initialization connection", e);
                }
            }
            if (lockAcquired) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT pg_advisory_unlock(?)")) {
                    statement.setLong(1, ADVISORY_LOCK_KEY);
                    statement.execute();
                } catch (SQLException e) {
                    LOG.warn("Could not release the FHIRbase initialization advisory lock", e);
                }
            }
        }
    }

    private DatabaseState classify(Connection connection) throws SQLException {
        int tableCount = countExpectedTables(connection);
        boolean hasMarkerObject = hasObject(connection, "SELECT to_regclass('public.transaction_id_seq') IS NOT NULL")
                || hasObject(connection, "SELECT to_regtype('public.resource_status') IS NOT NULL")
                || hasObject(connection, "SELECT to_regtype('public._resource') IS NOT NULL");

        if (tableCount == 0 && !hasMarkerObject && !hasUnexpectedUserObjects(connection)) {
            return DatabaseState.EMPTY;
        }
        if (tableCount != expectedTables.size() || !hasMarkerObject || !hasTableShape(connection)) {
            return DatabaseState.INCOMPATIBLE;
        }
        return isComplete(connection) ? DatabaseState.COMPLETE : DatabaseState.TABLES_WITHOUT_FUNCTIONS;
    }

    private boolean isComplete(Connection connection) throws SQLException {
        if (countExpectedTables(connection) != expectedTables.size() || !hasTableShape(connection)) {
            return false;
        }
        if (!hasObject(connection, "SELECT to_regclass('public.transaction_id_seq') IS NOT NULL")
                || !hasObject(connection, "SELECT to_regtype('public.resource_status') IS NOT NULL")
                || !hasObject(connection, "SELECT to_regtype('public._resource') IS NOT NULL")) {
            return false;
        }
        for (String function : REQUIRED_FUNCTIONS) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT to_regprocedure(?) IS NOT NULL")) {
                statement.setString(1, function);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next() || !result.getBoolean(1)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private boolean hasUnexpectedUserObjects(Connection connection) throws SQLException {
        String sql = "SELECT EXISTS (SELECT 1 FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') "
                + "AND n.nspname NOT LIKE 'pg\\_%' "
                + "AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f'))";
        return hasObject(connection, sql);
    }

    private boolean hasTableShape(Connection connection) throws SQLException {
        String sql = "SELECT table_name, column_name, data_type, udt_name "
                + "FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = ANY (?)";
        Map<String, Set<String>> columns = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setArray(1, connection.createArrayOf("text", expectedTables.toArray()));
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    String table = result.getString("table_name");
                    columns.computeIfAbsent(table, ignored -> new HashSet<>())
                            .add(result.getString("column_name") + ":"
                                    + result.getString("data_type") + ":"
                                    + result.getString("udt_name"));
                }
            }
        }

        Set<String> resourceColumns = Set.of(
                "id:text:text", "txid:bigint:int8", "ts:timestamp with time zone:timestamptz",
                "resource_type:text:text", "status:USER-DEFINED:resource_status", "resource:jsonb:jsonb");
        Set<String> transactionColumns = Set.of(
                "id:integer:int4", "ts:timestamp with time zone:timestamptz", "resource:jsonb:jsonb");
        for (String table : expectedTables) {
            Set<String> required = "transaction".equals(table) ? transactionColumns : resourceColumns;
            if (!columns.getOrDefault(table, Set.of()).containsAll(required)) {
                return false;
            }
        }
        return true;
    }

    private int countExpectedTables(Connection connection) throws SQLException {
        String sql = "SELECT count(*) FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p') "
                + "AND c.relname = ANY (?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setArray(1, connection.createArrayOf("text", expectedTables.toArray()));
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    private boolean hasObject(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            return result.next() && result.getBoolean(1);
        }
    }

    private void executeScript(Connection connection, String resourceName) throws SQLException {
        String script = readResource(resourceName);
        LOG.debug("Executing FHIRbase SQL resource {}", resourceName);
        // preferQueryMode=simple is set on the connection URL.  This preserves
        // all statements and nested dollar-quoted bodies in the PostgreSQL dump.
        try (Statement statement = connection.createStatement()) {
            statement.execute(script);
        }
    }

    private Connection openConnection(int timeoutSeconds) throws SQLException {
        return DriverManager.getConnection(withConnectionOptions(jdbcUrl, timeoutSeconds), username, password);
    }

    private String withConnectionOptions(String url, int timeoutSeconds) {
        String result = addConnectionOption(url, "preferQueryMode", "simple", false);
        // Replace a URL-provided connectTimeout. Otherwise a value such as
        // connectTimeout=0 could make a readiness attempt outlive its window.
        result = addConnectionOption(result, "connectTimeout", Integer.toString(timeoutSeconds), true);
        return addConnectionOption(result, "currentSchema", "public", false);
    }

    private String addConnectionOption(String url, String name, String value, boolean replaceExisting) {
        Pattern option = Pattern.compile("([?&])" + Pattern.quote(name) + "=[^&]*");
        Matcher matcher = option.matcher(url);
        if (matcher.find()) {
            if (!replaceExisting) {
                return url;
            }
            return matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + name + "=" + value));
        }
        return url + (url.contains("?") ? "&" : "?") + name + "=" + value;
    }

    private static long remainingMillis(long deadline) {
        return Math.max(0, Duration.ofNanos(deadline - System.nanoTime()).toMillis());
    }

    private Set<String> loadExpectedTables() {
        String schema = readResource(SCHEMA_RESOURCE);
        Matcher matcher = TABLE_DECLARATION.matcher(schema);
        Set<String> tables = new LinkedHashSet<>();
        while (matcher.find()) {
            String table = matcher.group(1);
            tables.add(table.startsWith("\"") ? table.substring(1, table.length() - 1) : table);
        }
        if (tables.isEmpty()) {
            throw new IllegalStateException("No FHIRbase tables were found in " + SCHEMA_RESOURCE);
        }
        return tables;
    }

    private String readResource(String resourceName) {
        try (InputStream input = FhirbaseSchemaInitializer.class.getResourceAsStream(resourceName)) {
            if (input == null) {
                throw new IllegalStateException("Missing FHIRbase SQL resource " + resourceName);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read FHIRbase SQL resource " + resourceName, e);
        }
    }

    private static String requireValue(String value, String name) {
        if (value == null || value.isBlank() || value.startsWith("${")) {
            throw new IllegalArgumentException("Missing database configuration value " + name);
        }
        return value;
    }

    private static long positive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be greater than zero");
        }
        return value;
    }

    private static int positive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be greater than zero");
        }
        return value;
    }

    private enum DatabaseState {
        EMPTY,
        TABLES_WITHOUT_FUNCTIONS,
        COMPLETE,
        INCOMPATIBLE
    }
}
