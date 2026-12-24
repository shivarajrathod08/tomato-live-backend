package com.tomatolive.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@Tag("postgres")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
public class IdentitySchemaPostgresIT {

    private static final String ALLOWED_DATABASE_NAME = "tomato_live_test";
    private static final Set<String> ALLOWED_LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "::1");

    private static HikariDataSource dataSource;
    private static MigrateResult migrateResult;

    @BeforeAll
    static void migrateDatabase() {
        String url = validateTestDbUrl(requireEnv("TEST_DB_URL"));
        String username = requireEnv("TEST_DB_USERNAME");
        String password = requireEnv("TEST_DB_PASSWORD");

        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        dataSource.setDriverClassName("org.postgresql.Driver");

        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .validateOnMigrate(true)
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .outOfOrder(false)
                .load();

        migrateResult = flyway.migrate();
    }

    @AfterAll
    static void closeDataSource() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    @Order(1)
    void appliesV1MigrationAndRecordsSuccessInFlywayHistory() throws SQLException {
        assertThat(migrateResult.success).isTrue();

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT version, script, success FROM flyway_schema_history WHERE version = '1'");
                ResultSet resultSet = statement.executeQuery()) {
            assertThat(resultSet.next()).isTrue();
            assertThat(resultSet.getString("version")).isEqualTo("1");
            assertThat(resultSet.getString("script")).isEqualTo("V1__create_identity_schema.sql");
            assertThat(resultSet.getBoolean("success")).isTrue();
        }
    }

    @Test
    @Order(2)
    void createsExpectedTablesColumnsForeignKeysConstraintsAndIndexes() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            List<String> tables = querySingleColumn(
                    connection,
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE' "
                            + "AND table_name IN ('users', 'customers', 'restaurants', 'riders') "
                            + "ORDER BY table_name");
            assertThat(tables).containsExactly("customers", "restaurants", "riders", "users");

            List<String> uuidPks = querySingleColumn(
                    connection,
                    "SELECT table_name || ':' || data_type FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND column_name = 'id' "
                            + "AND table_name IN ('users', 'customers', 'restaurants', 'riders') "
                            + "ORDER BY table_name");
            assertThat(uuidPks).containsExactly(
                    "customers:uuid",
                    "restaurants:uuid",
                    "riders:uuid",
                    "users:uuid");

            List<String> createdAtTypes = querySingleColumn(
                    connection,
                    "SELECT table_name || ':' || data_type FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND column_name = 'created_at' "
                            + "AND table_name IN ('users', 'customers', 'restaurants', 'riders') "
                            + "ORDER BY table_name");
            assertThat(createdAtTypes).containsExactly(
                    "customers:timestamp with time zone",
                    "restaurants:timestamp with time zone",
                    "riders:timestamp with time zone",
                    "users:timestamp with time zone");

            List<String> restrictForeignKeys = querySingleColumn(
                    connection,
                    "SELECT conname || ':' || confdeltype::text FROM pg_constraint "
                            + "WHERE contype = 'f' AND conrelid IN ("
                            + "'customers'::regclass, 'restaurants'::regclass, 'riders'::regclass) "
                            + "ORDER BY conname");
            assertThat(restrictForeignKeys).containsExactly(
                    "fk_customers_user:r",
                    "fk_restaurants_user:r",
                    "fk_riders_user:r");

            List<String> uniqueConstraints = querySingleColumn(
                    connection,
                    "SELECT conname FROM pg_constraint "
                            + "WHERE contype = 'u' AND conrelid IN ("
                            + "'customers'::regclass, 'restaurants'::regclass, 'riders'::regclass) "
                            + "ORDER BY conname");
            assertThat(uniqueConstraints).containsExactly(
                    "uq_customers_user_id",
                    "uq_restaurants_user_id",
                    "uq_riders_user_id");

            List<String> checkConstraints = querySingleColumn(
                    connection,
                    "SELECT conname FROM pg_constraint "
                            + "WHERE contype = 'c' AND conrelid IN ("
                            + "'users'::regclass, 'customers'::regclass, "
                            + "'restaurants'::regclass, 'riders'::regclass) "
                            + "ORDER BY conname");
            assertThat(checkConstraints).containsExactly(
                    "chk_customers_name_not_blank",
                    "chk_restaurants_latitude",
                    "chk_restaurants_longitude",
                    "chk_restaurants_name_not_blank",
                    "chk_riders_active_assignments_non_negative",
                    "chk_riders_capacity",
                    "chk_riders_capacity_limit",
                    "chk_riders_last_latitude",
                    "chk_riders_last_longitude",
                    "chk_riders_location_all_or_none",
                    "chk_riders_name_not_blank",
                    "chk_riders_reserved_offers_non_negative",
                    "chk_users_email_normalized",
                    "chk_users_email_not_blank",
                    "chk_users_password_hash_not_blank",
                    "chk_users_role");

            List<String> emailIndexes = querySingleColumn(
                    connection,
                    "SELECT indexdef FROM pg_indexes "
                            + "WHERE schemaname = 'public' AND indexname = 'uq_users_email_lower'");
            assertThat(emailIndexes)
                    .singleElement()
                    .asString()
                    .contains("UNIQUE INDEX uq_users_email_lower ON public.users USING btree (lower((email)::text))");
        }
    }

    @Test
    @Order(3)
    void enforcesAllIdentityConstraintsInsideRolledBackTransaction() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                UUID customerUserId = UUID.randomUUID();
                UUID restaurantUserId = UUID.randomUUID();
                UUID riderUserId = UUID.randomUUID();
                UUID secondRiderUserId = UUID.randomUUID();

                insertUser(connection, customerUserId, "alice@example.com", "hash-1", "CUSTOMER");
                insertUser(connection, restaurantUserId, "bistro@example.com", "hash-2", "RESTAURANT");
                insertUser(connection, riderUserId, "rider1@example.com", "hash-3", "RIDER");
                insertUser(connection, secondRiderUserId, "rider2@example.com", "hash-4", "RIDER");

                insertCustomer(connection, UUID.randomUUID(), customerUserId, "Alice");
                insertRestaurant(connection, UUID.randomUUID(), restaurantUserId, "Bistro", 17.385, 78.4867);
                insertRider(connection, UUID.randomUUID(), riderUserId, "Rider One", 2, 1, 1);

                assertSqlState(connection, "23505", () ->
                        insertUser(connection, UUID.randomUUID(), "alice@example.com", "hash-x", "CUSTOMER"));
                assertSqlState(connection, "23514", () ->
                        insertUser(connection, UUID.randomUUID(), "Alice@Example.com", "hash-x", "CUSTOMER"));
                assertSqlState(connection, "23514", () ->
                        insertUser(connection, UUID.randomUUID(), "   ", "hash-x", "CUSTOMER"));
                assertSqlState(connection, "23514", () ->
                        insertUser(connection, UUID.randomUUID(), "valid@example.com", "   ", "CUSTOMER"));
                assertSqlState(connection, "23514", () ->
                        insertUser(connection, UUID.randomUUID(), "role@example.com", "hash-x", "SUPERADMIN"));

                assertSqlState(connection, "23505", () ->
                        insertCustomer(connection, UUID.randomUUID(), customerUserId, "Duplicate Alice"));
                assertSqlState(connection, "23505", () ->
                        insertRestaurant(connection, UUID.randomUUID(), restaurantUserId, "Dup Bistro", 17.0, 78.0));
                assertSqlState(connection, "23505", () ->
                        insertRider(connection, UUID.randomUUID(), riderUserId, "Dup Rider", 2, 0, 0));

                assertSqlState(connection, "23514", () ->
                        insertRestaurant(connection, UUID.randomUUID(), secondRiderUserId, "Bad Lat", 90.1, 78.0));
                assertSqlState(connection, "23514", () ->
                        insertRestaurant(connection, UUID.randomUUID(), secondRiderUserId, "Low Lat", -90.1, 78.0));
                assertSqlState(connection, "23514", () ->
                        insertRestaurant(connection, UUID.randomUUID(), secondRiderUserId, "Bad Lng", 17.0, 180.1));
                assertSqlState(connection, "23514", () ->
                        insertRestaurant(connection, UUID.randomUUID(), secondRiderUserId, "Low Lng", 17.0, -180.1));
                assertSqlState(connection, "23514", () ->
                        insertRestaurant(connection, UUID.randomUUID(), secondRiderUserId, "NaN Lat", Double.NaN, 78.0));

                assertSqlState(connection, "23514", () ->
                        insertRider(connection, UUID.randomUUID(), secondRiderUserId, "Cap Zero", 0, 0, 0));
                assertSqlState(connection, "23514", () ->
                        insertRider(connection, UUID.randomUUID(), secondRiderUserId, "Cap Three", 3, 0, 0));
                assertSqlState(connection, "23514", () ->
                        insertRider(connection, UUID.randomUUID(), secondRiderUserId, "Neg Active", 2, -1, 0));
                assertSqlState(connection, "23514", () ->
                        insertRider(connection, UUID.randomUUID(), secondRiderUserId, "Neg Reserved", 2, 0, -1));
                assertSqlState(connection, "23514", () ->
                        insertRider(connection, UUID.randomUUID(), secondRiderUserId, "Over Cap 1", 1, 1, 1));
                assertSqlState(connection, "23514", () ->
                        insertRider(connection, UUID.randomUUID(), secondRiderUserId, "Over Cap 2", 2, 2, 1));

                assertSqlState(connection, "23503", () -> deleteUser(connection, customerUserId));
                assertSqlState(connection, "23503", () -> deleteUser(connection, restaurantUserId));
                assertSqlState(connection, "23503", () -> deleteUser(connection, riderUserId));
            } finally {
                connection.rollback();
            }

            assertThat(countRows(connection, "users")).isZero();
            assertThat(countRows(connection, "customers")).isZero();
            assertThat(countRows(connection, "restaurants")).isZero();
            assertThat(countRows(connection, "riders")).isZero();
        }
    }

    private static void assertSqlState(
            Connection connection, String expectedState, SqlAction action) throws SQLException {
        Savepoint savepoint = connection.setSavepoint();
        assertThatThrownBy(action::run)
                .isInstanceOf(SQLException.class)
                .satisfies(error -> assertThat(((SQLException) error).getSQLState()).isEqualTo(expectedState));
        connection.rollback(savepoint);
        connection.releaseSavepoint(savepoint);
    }

    private static void insertUser(
            Connection connection, UUID id, String email, String passwordHash, String role)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setString(2, email);
            statement.setString(3, passwordHash);
            statement.setString(4, role);
            statement.executeUpdate();
        }
    }

    private static void insertCustomer(
            Connection connection, UUID id, UUID userId, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, userId);
            statement.setString(3, name);
            statement.executeUpdate();
        }
    }

    private static void insertRestaurant(
            Connection connection, UUID id, UUID userId, String name, double latitude, double longitude)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, userId);
            statement.setString(3, name);
            statement.setDouble(4, latitude);
            statement.setDouble(5, longitude);
            statement.executeUpdate();
        }
    }

    private static void insertRider(
            Connection connection,
            UUID id,
            UUID userId,
            String name,
            int capacity,
            int activeAssignments,
            int reservedOffers) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO riders (id, user_id, name, capacity, active_assignments, reserved_offers) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, userId);
            statement.setString(3, name);
            statement.setInt(4, capacity);
            statement.setInt(5, activeAssignments);
            statement.setInt(6, reservedOffers);
            statement.executeUpdate();
        }
    }

    private static void deleteUser(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM users WHERE id = ?")) {
            statement.setObject(1, id);
            statement.executeUpdate();
        }
    }

    private static List<String> querySingleColumn(Connection connection, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                values.add(resultSet.getString(1));
            }
        }
        return values;
    }

    private static int countRows(Connection connection, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table);
                ResultSet resultSet = statement.executeQuery()) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }

    public static String validateTestDbUrl(String url) {
        if (url == null || !url.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException(
                    "TEST_DB_URL must use jdbc:postgresql:// with a loopback host and database "
                            + ALLOWED_DATABASE_NAME + ".");
        }
        URI uri;
        try {
            uri = URI.create(url.substring("jdbc:".length()));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                    "TEST_DB_URL is malformed; expected loopback host and database "
                            + ALLOWED_DATABASE_NAME + ".");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                    "TEST_DB_URL must not embed credentials; use TEST_DB_USERNAME and TEST_DB_PASSWORD.");
        }
        String rawHost = uri.getHost();
        if (rawHost == null) {
            throw new IllegalArgumentException(
                    "TEST_DB_URL must specify a loopback host: 127.0.0.1, localhost, or ::1.");
        }
        String host = stripIpv6Brackets(rawHost).toLowerCase(Locale.ROOT);
        if (!ALLOWED_LOOPBACK_HOSTS.contains(host)) {
            throw new IllegalArgumentException(
                    "TEST_DB_URL host is not allowed; only loopback hosts (127.0.0.1, localhost, ::1) are permitted.");
        }
        String path = uri.getPath();
        if (!("/" + ALLOWED_DATABASE_NAME).equals(path)) {
            throw new IllegalArgumentException(
                    "TEST_DB_URL must target database " + ALLOWED_DATABASE_NAME + " exactly.");
        }
        return url;
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }

    @FunctionalInterface
    interface SqlAction {
        void run() throws SQLException;
    }
}
