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
import java.sql.Types;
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
class PaymentSchemaPostgresIT {

    private static final String VALID_SHA256 =
            "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";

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
    void appliesV1ThroughV3MigrationsAndRecordsSuccessInFlywayHistory() throws SQLException {
        assertThat(migrateResult.success).isTrue();

        try (Connection connection = dataSource.getConnection()) {
            List<String> history = querySingleColumn(
                    connection,
                    "SELECT version || ':' || script || ':' || success::text "
                            + "FROM flyway_schema_history "
                            + "WHERE version IN ('1', '2', '3') "
                            + "ORDER BY version");
            assertThat(history).containsExactly(
                    "1:V1__create_identity_schema.sql:true",
                    "2:V2__create_order_schema.sql:true",
                    "3:V3__create_payment_schema.sql:true");
        }
    }

    @Test
    @Order(2)
    void createsExpectedPaymentTablesColumnsForeignKeysConstraintsAndIndexes() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            List<String> tables = querySingleColumn(
                    connection,
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE' "
                            + "AND table_name IN ('payments', 'payment_webhook_events') "
                            + "ORDER BY table_name");
            assertThat(tables).containsExactly("payment_webhook_events", "payments");

            List<String> uuidPks = querySingleColumn(
                    connection,
                    "SELECT table_name || ':' || data_type FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND column_name = 'id' "
                            + "AND table_name IN ('payments', 'payment_webhook_events') "
                            + "ORDER BY table_name");
            assertThat(uuidPks).containsExactly(
                    "payment_webhook_events:uuid",
                    "payments:uuid");

            List<String> numericColumns = querySingleColumn(
                    connection,
                    "SELECT table_name || '.' || column_name || ':' || data_type || '(' "
                            + "|| numeric_precision || ',' || numeric_scale || ')' "
                            + "FROM information_schema.columns "
                            + "WHERE table_schema = 'public' "
                            + "AND table_name IN ('payments', 'payment_webhook_events') "
                            + "AND column_name = 'amount' "
                            + "ORDER BY table_name");
            assertThat(numericColumns).containsExactly(
                    "payment_webhook_events.amount:numeric(12,2)",
                    "payments.amount:numeric(12,2)");

            List<String> fixedCharColumns = querySingleColumn(
                    connection,
                    "SELECT table_name || '.' || column_name || ':' || data_type || '(' "
                            + "|| character_maximum_length || ')' "
                            + "FROM information_schema.columns "
                            + "WHERE table_schema = 'public' "
                            + "AND ((table_name = 'payments' AND column_name = 'currency') "
                            + "OR (table_name = 'payment_webhook_events' AND column_name = 'payload_sha256')) "
                            + "ORDER BY table_name, column_name");
            assertThat(fixedCharColumns).containsExactly(
                    "payment_webhook_events.payload_sha256:character(64)",
                    "payments.currency:character(3)");

            List<String> timestamps = querySingleColumn(
                    connection,
                    "SELECT table_name || '.' || column_name || ':' || data_type "
                            + "FROM information_schema.columns "
                            + "WHERE table_schema = 'public' "
                            + "AND ((table_name = 'payments' AND column_name IN ('created_at', 'updated_at')) "
                            + "OR (table_name = 'payment_webhook_events' AND column_name IN ('received_at', 'processed_at'))) "
                            + "ORDER BY table_name, column_name");
            assertThat(timestamps).containsExactly(
                    "payment_webhook_events.processed_at:timestamp with time zone",
                    "payment_webhook_events.received_at:timestamp with time zone",
                    "payments.created_at:timestamp with time zone",
                    "payments.updated_at:timestamp with time zone");

            List<String> restrictForeignKeys = querySingleColumn(
                    connection,
                    "SELECT conname || ':' || confdeltype::text FROM pg_constraint "
                            + "WHERE contype = 'f' AND conrelid IN ("
                            + "'payments'::regclass, 'payment_webhook_events'::regclass) "
                            + "ORDER BY conname");
            assertThat(restrictForeignKeys).containsExactly(
                    "fk_payment_webhook_events_order:r",
                    "fk_payments_order:r");

            List<String> uniqueConstraints = querySingleColumn(
                    connection,
                    "SELECT conname FROM pg_constraint "
                            + "WHERE contype = 'u' AND conrelid IN ("
                            + "'payments'::regclass, 'payment_webhook_events'::regclass) "
                            + "ORDER BY conname");
            assertThat(uniqueConstraints).containsExactly("uq_payment_webhook_events_provider_event");

            List<String> checkConstraints = querySingleColumn(
                    connection,
                    "SELECT conname FROM pg_constraint "
                            + "WHERE contype = 'c' AND conrelid IN ("
                            + "'payments'::regclass, 'payment_webhook_events'::regclass) "
                            + "ORDER BY conname");
            assertThat(checkConstraints).containsExactly(
                    "chk_payment_webhook_events_amount_non_negative",
                    "chk_payment_webhook_events_event_id_not_blank",
                    "chk_payment_webhook_events_event_type_not_blank",
                    "chk_payment_webhook_events_outcome",
                    "chk_payment_webhook_events_payload_sha256_hex",
                    "chk_payment_webhook_events_provider_not_blank",
                    "chk_payments_amount_non_negative",
                    "chk_payments_currency_iso",
                    "chk_payments_provider_not_blank",
                    "chk_payments_provider_reference_not_blank",
                    "chk_payments_status");

            List<String> partialIndexes = querySingleColumn(
                    connection,
                    "SELECT indexname || ':' || indexdef FROM pg_indexes "
                            + "WHERE schemaname = 'public' "
                            + "AND indexname IN ('uq_payments_order_succeeded', 'uq_payments_provider_reference') "
                            + "ORDER BY indexname");
            assertThat(partialIndexes).hasSize(2);
            assertThat(partialIndexes.get(0))
                    .startsWith("uq_payments_order_succeeded:")
                    .contains("UNIQUE INDEX")
                    .contains("(order_id)")
                    .contains("WHERE ((status)::text = 'SUCCEEDED'::text)");
            assertThat(partialIndexes.get(1))
                    .startsWith("uq_payments_provider_reference:")
                    .contains("UNIQUE INDEX")
                    .contains("(provider, provider_reference)")
                    .contains("WHERE (provider_reference IS NOT NULL)");

            List<String> lookupIndexes = querySingleColumn(
                    connection,
                    "SELECT indexname FROM pg_indexes "
                            + "WHERE schemaname = 'public' "
                            + "AND indexname IN ('idx_payments_order_id', 'idx_payment_webhook_events_order_id') "
                            + "ORDER BY indexname");
            assertThat(lookupIndexes).containsExactly(
                    "idx_payment_webhook_events_order_id",
                    "idx_payments_order_id");
        }
    }

    @Test
    @Order(3)
    void enforcesAllPaymentAndWebhookConstraintsInsideRolledBackTransaction() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                UUID customerUserId = UUID.randomUUID();
                UUID restaurantUserId = UUID.randomUUID();
                UUID customerId = UUID.randomUUID();
                UUID restaurantId = UUID.randomUUID();
                UUID orderId1 = UUID.randomUUID();
                UUID orderId2 = UUID.randomUUID();

                insertUser(connection, customerUserId, "pay-c@example.com", "hash-1", "CUSTOMER");
                insertUser(connection, restaurantUserId, "pay-r@example.com", "hash-2", "RESTAURANT");
                insertCustomer(connection, customerId, customerUserId, "Pay Customer");
                insertRestaurant(connection, restaurantId, restaurantUserId, "Pay Bistro", 17.385, 78.4867);
                insertOrder(connection, orderId1, customerId, restaurantId, "idem-1", "fp-1");
                insertOrder(connection, orderId2, customerId, restaurantId, "idem-2", "fp-2");

                insertPayment(connection, UUID.randomUUID(), orderId1, "razorpay", null, new BigDecimal("100.00"), "INR", "FAILED");
                insertPayment(connection, UUID.randomUUID(), orderId1, "razorpay", null, new BigDecimal("100.00"), "INR", "FAILED");
                insertPayment(connection, UUID.randomUUID(), orderId1, "razorpay", "pay_ref_1", new BigDecimal("100.00"), "INR", "SUCCEEDED");
                insertPayment(connection, UUID.randomUUID(), orderId2, "stripe", "pay_ref_1", new BigDecimal("100.00"), "INR", "PENDING");

                assertSqlState(connection, "23505", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId1, "razorpay", "pay_ref_2",
                        new BigDecimal("100.00"), "INR", "SUCCEEDED"));
                assertSqlState(connection, "23505", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId2, "razorpay", "pay_ref_1",
                        new BigDecimal("100.00"), "INR", "FAILED"));
                assertSqlState(connection, "23514", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId2, "   ", null,
                        new BigDecimal("50.00"), "INR", "PENDING"));
                assertSqlState(connection, "23514", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId2, "razorpay", "   ",
                        new BigDecimal("50.00"), "INR", "PENDING"));
                assertSqlState(connection, "23514", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId2, "razorpay", null,
                        new BigDecimal("-0.01"), "INR", "PENDING"));
                assertSqlState(connection, "23514", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId2, "razorpay", null,
                        new BigDecimal("50.00"), "inr", "PENDING"));
                assertSqlState(connection, "23514", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId2, "razorpay", null,
                        new BigDecimal("50.00"), "IN", "PENDING"));
                assertSqlState(connection, "23514", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId2, "razorpay", null,
                        new BigDecimal("50.00"), "IN1", "PENDING"));
                assertSqlState(connection, "23514", () -> insertPayment(
                        connection, UUID.randomUUID(), orderId2, "razorpay", null,
                        new BigDecimal("50.00"), "INR", "REFUNDED"));

                insertWebhookEvent(connection, UUID.randomUUID(), "razorpay", "evt_1", "payment.succeeded", orderId1, new BigDecimal("100.00"), VALID_SHA256, "PROCESSED");
                insertWebhookEvent(connection, UUID.randomUUID(), "stripe", "evt_1", "payment.succeeded", null, null, VALID_SHA256, "RECEIVED");
                insertWebhookEvent(connection, UUID.randomUUID(), "razorpay", "evt_2", "payment.failed", null, new BigDecimal("0.00"), VALID_SHA256, "REJECTED");
                insertWebhookEvent(connection, UUID.randomUUID(), "razorpay", "evt_3", "payment.succeeded", orderId1, new BigDecimal("100.00"), VALID_SHA256, "DUPLICATE");

                assertSqlState(connection, "23505", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "razorpay", "evt_1", "payment.succeeded",
                        orderId1, new BigDecimal("100.00"), VALID_SHA256, "DUPLICATE"));
                assertSqlState(connection, "23514", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "   ", "evt_blank_p", "payment.succeeded",
                        null, null, VALID_SHA256, "RECEIVED"));
                assertSqlState(connection, "23514", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "razorpay", "   ", "payment.succeeded",
                        null, null, VALID_SHA256, "RECEIVED"));
                assertSqlState(connection, "23514", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "razorpay", "evt_blank_t", "   ",
                        null, null, VALID_SHA256, "RECEIVED"));
                assertSqlState(connection, "23514", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "razorpay", "evt_neg_amt", "payment.succeeded",
                        null, new BigDecimal("-1.00"), VALID_SHA256, "RECEIVED"));
                assertSqlState(connection, "23514", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "razorpay", "evt_upper_sha", "payment.succeeded",
                        null, null, VALID_SHA256.toUpperCase(), "RECEIVED"));
                assertSqlState(connection, "23514", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "razorpay", "evt_short_sha", "payment.succeeded",
                        null, null, "abcd", "RECEIVED"));
                assertSqlState(connection, "23514", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "razorpay", "evt_nonhex_sha", "payment.succeeded",
                        null, null, "g".repeat(64), "RECEIVED"));
                assertSqlState(connection, "23514", () -> insertWebhookEvent(
                        connection, UUID.randomUUID(), "razorpay", "evt_bad_out", "payment.succeeded",
                        null, null, VALID_SHA256, "IGNORED"));

                assertSqlState(connection, "23503", () -> deleteById(connection, "orders", orderId1));
                assertSqlState(connection, "23503", () -> deleteById(connection, "orders", orderId2));
            } finally {
                connection.rollback();
            }

            assertThat(countRows(connection, "payment_webhook_events")).isZero();
            assertThat(countRows(connection, "payments")).isZero();
            assertThat(countRows(connection, "orders")).isZero();
            assertThat(countRows(connection, "customers")).isZero();
            assertThat(countRows(connection, "restaurants")).isZero();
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
                        + "VALUES (?, ?, ?, 'PLACED', 'PENDING', 100.00, 17.40, 78.50, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, customerId);
            statement.setObject(3, restaurantId);
            statement.setString(4, idempotencyKey);
            statement.setString(5, requestFingerprint);
            statement.executeUpdate();
        }
    }

    private static void insertPayment(
            Connection connection,
            UUID id,
            UUID orderId,
            String provider,
            String providerReference,
            BigDecimal amount,
            String currency,
            String status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO payments (id, order_id, provider, provider_reference, amount, currency, status) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, orderId);
            statement.setString(3, provider);
            if (providerReference == null) {
                statement.setNull(4, Types.VARCHAR);
            } else {
                statement.setString(4, providerReference);
            }
            statement.setBigDecimal(5, amount);
            statement.setString(6, currency);
            statement.setString(7, status);
            statement.executeUpdate();
        }
    }

    private static void insertWebhookEvent(
            Connection connection,
            UUID id,
            String provider,
            String eventId,
            String eventType,
            UUID orderId,
            BigDecimal amount,
            String payloadSha256,
            String outcome) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO payment_webhook_events "
                        + "(id, provider, event_id, event_type, order_id, amount, payload_sha256, outcome) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setString(2, provider);
            statement.setString(3, eventId);
            statement.setString(4, eventType);
            if (orderId == null) {
                statement.setNull(5, Types.OTHER);
            } else {
                statement.setObject(5, orderId);
            }
            if (amount == null) {
                statement.setNull(6, Types.NUMERIC);
            } else {
                statement.setBigDecimal(6, amount);
            }
            statement.setString(7, payloadSha256);
            statement.setString(8, outcome);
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
