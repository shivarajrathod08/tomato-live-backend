package com.tomatolive.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
class DispatchSchemaPostgresIT {

    private static HikariDataSource dataSource;
    private static MigrateResult migrateResult;

    @BeforeAll
    static void migrateDatabase() {
        String url = IdentitySchemaPostgresIT.validateTestDbUrl(requireEnv("TEST_DB_URL"));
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
    void appliesV1ThroughV4MigrationsAndRecordsSuccessInFlywayHistory() throws SQLException {
        assertThat(migrateResult.success).isTrue();

        try (Connection connection = dataSource.getConnection()) {
            List<String> history = querySingleColumn(
                    connection,
                    "SELECT version || ':' || script || ':' || success::text "
                            + "FROM flyway_schema_history "
                            + "WHERE version IN ('1', '2', '3', '4') "
                            + "ORDER BY version");
            assertThat(history).containsExactly(
                    "1:V1__create_identity_schema.sql:true",
                    "2:V2__create_order_schema.sql:true",
                    "3:V3__create_payment_schema.sql:true",
                    "4:V4__create_dispatch_schema.sql:true");
        }
    }

    @Test
    @Order(2)
    void enforcesCompositeOfferAssignmentConsistencyAndDistanceValidation() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                UUID customerUserId = UUID.randomUUID();
                UUID restaurantUserId = UUID.randomUUID();
                UUID riderUserId1 = UUID.randomUUID();
                UUID riderUserId2 = UUID.randomUUID();
                UUID customerId = UUID.randomUUID();
                UUID restaurantId = UUID.randomUUID();
                UUID riderId1 = UUID.randomUUID();
                UUID riderId2 = UUID.randomUUID();
                UUID orderId1 = UUID.randomUUID();
                UUID orderId2 = UUID.randomUUID();
                UUID acceptedOfferId = UUID.randomUUID();
                UUID secondAcceptedOfferId = UUID.randomUUID();
                UUID pendingOfferId = UUID.randomUUID();

                Instant createdAt = Instant.parse("2026-12-22T07:00:00Z");
                Instant expiresAt = createdAt.plusSeconds(30);

                insertUser(connection, customerUserId, "disp-c@example.com", "hash-1", "CUSTOMER");
                insertUser(connection, restaurantUserId, "disp-r@example.com", "hash-2", "RESTAURANT");
                insertUser(connection, riderUserId1, "disp-r1@example.com", "hash-3", "RIDER");
                insertUser(connection, riderUserId2, "disp-r2@example.com", "hash-4", "RIDER");

                insertCustomer(connection, customerId, customerUserId, "Dispatch Customer");
                insertRestaurant(connection, restaurantId, restaurantUserId, "Dispatch Bistro", 17.385, 78.4867);
                insertRider(connection, riderId1, riderUserId1, "Rider One");
                insertRider(connection, riderId2, riderUserId2, "Rider Two");

                insertOrder(connection, orderId1, customerId, restaurantId, "disp-idem-1", "fp-1");
                insertOrder(connection, orderId2, customerId, restaurantId, "disp-idem-2", "fp-2");

                insertOffer(connection, acceptedOfferId, orderId1, riderId1, "ACCEPTED", new BigDecimal("0.00"), createdAt, expiresAt);
                insertOffer(connection, secondAcceptedOfferId, orderId1, riderId2, "ACCEPTED", new BigDecimal("99999999.99"), createdAt, expiresAt);
                insertOffer(connection, pendingOfferId, orderId2, riderId2, "PENDING", new BigDecimal("1250.50"), createdAt, expiresAt);

                insertAssignment(connection, UUID.randomUUID(), orderId1, riderId1, acceptedOfferId, "ACTIVE");

                assertSqlState(connection, "23503", () -> insertAssignment(
                        connection, UUID.randomUUID(), orderId2, riderId2, secondAcceptedOfferId, "ACTIVE"));
                assertSqlState(connection, "23503", () -> insertAssignment(
                        connection, UUID.randomUUID(), orderId1, riderId1, secondAcceptedOfferId, "CANCELLED"));
                assertSqlState(connection, "23505", () -> insertAssignment(
                        connection, UUID.randomUUID(), orderId1, riderId1, acceptedOfferId, "CANCELLED"));
                assertSqlState(connection, "23505", () -> insertAssignment(
                        connection, UUID.randomUUID(), orderId1, riderId2, secondAcceptedOfferId, "ACTIVE"));
                assertSqlState(connection, "23505", () -> insertOffer(
                        connection, UUID.randomUUID(), orderId2, riderId1, "PENDING", new BigDecimal("500.00"), createdAt, expiresAt));

                assertSqlState(connection, "23514", () -> insertOffer(
                        connection, UUID.randomUUID(), orderId2, riderId1, "UNKNOWN", new BigDecimal("100.00"), createdAt, expiresAt));
                assertSqlState(connection, "23514", () -> insertOffer(
                        connection, UUID.randomUUID(), orderId2, riderId1, "EXPIRED", new BigDecimal("-0.01"), createdAt, expiresAt));
                assertSqlState(connection, "23514", () -> insertRawDistanceOffer(
                        connection, UUID.randomUUID(), orderId2, riderId1, "EXPIRED", "'NaN'::numeric", createdAt, expiresAt));
                assertSqlState(connection, "22003", () -> insertRawDistanceOffer(
                        connection, UUID.randomUUID(), orderId2, riderId1, "EXPIRED", "'Infinity'::numeric", createdAt, expiresAt));
                assertSqlState(connection, "22003", () -> insertRawDistanceOffer(
                        connection, UUID.randomUUID(), orderId2, riderId1, "EXPIRED", "'-Infinity'::numeric", createdAt, expiresAt));
                assertSqlState(connection, "22003", () -> insertOffer(
                        connection, UUID.randomUUID(), orderId2, riderId1, "EXPIRED", new BigDecimal("100000000.00"), createdAt, expiresAt));
                assertSqlState(connection, "23514", () -> insertOffer(
                        connection, UUID.randomUUID(), orderId2, riderId1, "EXPIRED", new BigDecimal("100.00"), expiresAt, createdAt));

                assertSqlState(connection, "23514", () -> insertAssignment(
                        connection, UUID.randomUUID(), orderId1, riderId2, secondAcceptedOfferId, "INVALID"));
                assertSqlState(connection, "23514", () -> insertReleasedAssignment(
                        connection, UUID.randomUUID(), orderId1, riderId2, secondAcceptedOfferId, "CANCELLED", expiresAt, createdAt));

                insertOutboxEvent(connection, UUID.randomUUID(), "ORDER", orderId1, "ORDER_READY_FOR_DISPATCH", "{\"orderId\":\"test\"}");
                assertSqlState(connection, "23505", () -> insertOutboxEvent(
                        connection, UUID.randomUUID(), "ORDER", orderId1, "ORDER_READY_FOR_DISPATCH", "{\"orderId\":\"dup\"}"));
                assertSqlState(connection, "23514", () -> insertOutboxRow(
                        connection, UUID.randomUUID(), "   ", orderId2, "EVT", "PENDING", 0, null));
                assertSqlState(connection, "23514", () -> insertOutboxRow(
                        connection, UUID.randomUUID(), "ORDER", orderId2, "   ", "PENDING", 0, null));
                assertSqlState(connection, "23514", () -> insertOutboxRow(
                        connection, UUID.randomUUID(), "ORDER", orderId2, "EVT_BAD_STATUS", "DEAD", 0, null));
                assertSqlState(connection, "23514", () -> insertOutboxRow(
                        connection, UUID.randomUUID(), "ORDER", orderId2, "EVT_NEG_ATTEMPTS", "PENDING", -1, null));
                assertSqlState(connection, "23514", () -> insertOutboxRow(
                        connection, UUID.randomUUID(), "ORDER", orderId2, "EVT_BLANK_LOCK", "PROCESSING", 1, "   "));

                assertSqlState(connection, "23503", () -> deleteById(connection, "dispatch_offers", acceptedOfferId));
                assertSqlState(connection, "23503", () -> deleteById(connection, "orders", orderId1));
                assertSqlState(connection, "23503", () -> deleteById(connection, "riders", riderId1));
            } finally {
                connection.rollback();
            }

            assertThat(countRows(connection, "outbox_events")).isZero();
            assertThat(countRows(connection, "rider_assignments")).isZero();
            assertThat(countRows(connection, "dispatch_offers")).isZero();
            assertThat(countRows(connection, "orders")).isZero();
            assertThat(countRows(connection, "riders")).isZero();
            assertThat(countRows(connection, "restaurants")).isZero();
            assertThat(countRows(connection, "customers")).isZero();
            assertThat(countRows(connection, "users")).isZero();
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
            Connection connection, UUID id, UUID userId, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO riders (id, user_id, name) VALUES (?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, userId);
            statement.setString(3, name);
            statement.executeUpdate();
        }
    }

    private static void insertOrder(
            Connection connection,
            UUID id,
            UUID customerId,
            UUID restaurantId,
            String idempotencyKey,
            String requestFingerprint) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, "
                        + "total_amount, delivery_latitude, delivery_longitude, "
                        + "idempotency_key, request_fingerprint) "
                        + "VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 100.00, 17.40, 78.50, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, customerId);
            statement.setObject(3, restaurantId);
            statement.setString(4, idempotencyKey);
            statement.setString(5, requestFingerprint);
            statement.executeUpdate();
        }
    }

    private static void insertOffer(
            Connection connection,
            UUID id,
            UUID orderId,
            UUID riderId,
            String status,
            BigDecimal distanceMeters,
            Instant createdAt,
            Instant expiresAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO dispatch_offers "
                        + "(id, order_id, rider_id, status, distance_meters, created_at, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, orderId);
            statement.setObject(3, riderId);
            statement.setString(4, status);
            statement.setBigDecimal(5, distanceMeters);
            statement.setTimestamp(6, Timestamp.from(createdAt));
            statement.setTimestamp(7, Timestamp.from(expiresAt));
            statement.executeUpdate();
        }
    }

    private static void insertRawDistanceOffer(
            Connection connection,
            UUID id,
            UUID orderId,
            UUID riderId,
            String status,
            String sqlDistanceExpression,
            Instant createdAt,
            Instant expiresAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO dispatch_offers "
                        + "(id, order_id, rider_id, status, distance_meters, created_at, expires_at) "
                        + "VALUES (?, ?, ?, ?, " + sqlDistanceExpression + ", ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, orderId);
            statement.setObject(3, riderId);
            statement.setString(4, status);
            statement.setTimestamp(5, Timestamp.from(createdAt));
            statement.setTimestamp(6, Timestamp.from(expiresAt));
            statement.executeUpdate();
        }
    }

    private static void insertAssignment(
            Connection connection,
            UUID id,
            UUID orderId,
            UUID riderId,
            UUID offerId,
            String status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO rider_assignments (id, order_id, rider_id, offer_id, status) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, orderId);
            statement.setObject(3, riderId);
            statement.setObject(4, offerId);
            statement.setString(5, status);
            statement.executeUpdate();
        }
    }

    private static void insertOutboxEvent(
            Connection connection,
            UUID id,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String jsonPayload) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload) "
                        + "VALUES (?, ?, ?, ?, ?::jsonb)")) {
            statement.setObject(1, id);
            statement.setString(2, aggregateType);
            statement.setObject(3, aggregateId);
            statement.setString(4, eventType);
            statement.setString(5, jsonPayload);
            statement.executeUpdate();
        }
    }

    private static void insertReleasedAssignment(
            Connection connection,
            UUID id,
            UUID orderId,
            UUID riderId,
            UUID offerId,
            String status,
            Instant assignedAt,
            Instant releasedAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO rider_assignments "
                        + "(id, order_id, rider_id, offer_id, status, assigned_at, released_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, orderId);
            statement.setObject(3, riderId);
            statement.setObject(4, offerId);
            statement.setString(5, status);
            statement.setTimestamp(6, Timestamp.from(assignedAt));
            statement.setTimestamp(7, Timestamp.from(releasedAt));
            statement.executeUpdate();
        }
    }

    private static void insertOutboxRow(
            Connection connection,
            UUID id,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String status,
            int attempts,
            String lockedBy) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO outbox_events "
                        + "(id, aggregate_type, aggregate_id, event_type, payload, status, attempts, locked_by) "
                        + "VALUES (?, ?, ?, ?, '{}'::jsonb, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setString(2, aggregateType);
            statement.setObject(3, aggregateId);
            statement.setString(4, eventType);
            statement.setString(5, status);
            statement.setInt(6, attempts);
            statement.setString(7, lockedBy);
            statement.executeUpdate();
        }
    }

    private static void deleteById(Connection connection, String table, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM " + table + " WHERE id = ?")) {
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
