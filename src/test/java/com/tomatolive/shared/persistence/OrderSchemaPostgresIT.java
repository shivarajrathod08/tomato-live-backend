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
class OrderSchemaPostgresIT {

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
    void appliesV1AndV2MigrationsAndRecordsSuccessInFlywayHistory() throws SQLException {
        assertThat(migrateResult.success).isTrue();

        try (Connection connection = dataSource.getConnection()) {
            List<String> history = querySingleColumn(
                    connection,
                    "SELECT version || ':' || script || ':' || success::text "
                            + "FROM flyway_schema_history "
                            + "WHERE version IN ('1', '2') "
                            + "ORDER BY version");
            assertThat(history).containsExactly(
                    "1:V1__create_identity_schema.sql:true",
                    "2:V2__create_order_schema.sql:true");
        }
    }

    @Test
    @Order(2)
    void createsExpectedOrderTablesColumnsForeignKeysConstraintsAndIndexes() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            List<String> tables = querySingleColumn(
                    connection,
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE' "
                            + "AND table_name IN ('orders', 'order_items', 'order_status_history') "
                            + "ORDER BY table_name");
            assertThat(tables).containsExactly("order_items", "order_status_history", "orders");

            List<String> uuidPks = querySingleColumn(
                    connection,
                    "SELECT table_name || ':' || data_type FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND column_name = 'id' "
                            + "AND table_name IN ('orders', 'order_items', 'order_status_history') "
                            + "ORDER BY table_name");
            assertThat(uuidPks).containsExactly(
                    "order_items:uuid",
                    "order_status_history:uuid",
                    "orders:uuid");

            List<String> numericColumns = querySingleColumn(
                    connection,
                    "SELECT table_name || '.' || column_name || ':' || data_type || '(' "
                            + "|| numeric_precision || ',' || numeric_scale || ')' "
                            + "FROM information_schema.columns "
                            + "WHERE table_schema = 'public' "
                            + "AND ((table_name = 'orders' AND column_name = 'total_amount') "
                            + "OR (table_name = 'order_items' AND column_name IN ('unit_price', 'line_total'))) "
                            + "ORDER BY table_name, column_name");
            assertThat(numericColumns).containsExactly(
                    "order_items.line_total:numeric(12,2)",
                    "order_items.unit_price:numeric(12,2)",
                    "orders.total_amount:numeric(12,2)");

            List<String> timestamps = querySingleColumn(
                    connection,
                    "SELECT table_name || '.' || column_name || ':' || data_type "
                            + "FROM information_schema.columns "
                            + "WHERE table_schema = 'public' "
                            + "AND ((table_name = 'orders' AND column_name IN ('created_at', 'updated_at')) "
                            + "OR (table_name = 'order_status_history' AND column_name = 'occurred_at')) "
                            + "ORDER BY table_name, column_name");
            assertThat(timestamps).containsExactly(
                    "order_status_history.occurred_at:timestamp with time zone",
                    "orders.created_at:timestamp with time zone",
                    "orders.updated_at:timestamp with time zone");

            List<String> snapshotColumn = querySingleColumn(
                    connection,
                    "SELECT data_type FROM information_schema.columns "
                            + "WHERE table_schema = 'public' AND table_name = 'orders' "
                            + "AND column_name = 'response_snapshot'");
            assertThat(snapshotColumn).containsExactly("jsonb");

            List<String> restrictForeignKeys = querySingleColumn(
                    connection,
                    "SELECT conname || ':' || confdeltype::text FROM pg_constraint "
                            + "WHERE contype = 'f' AND conrelid IN ("
                            + "'orders'::regclass, 'order_items'::regclass, 'order_status_history'::regclass) "
                            + "ORDER BY conname");
            assertThat(restrictForeignKeys).containsExactly(
                    "fk_order_items_order:r",
                    "fk_order_status_history_changed_by_user:r",
                    "fk_order_status_history_order:r",
                    "fk_orders_customer:r",
                    "fk_orders_restaurant:r");

            List<String> uniqueConstraints = querySingleColumn(
                    connection,
                    "SELECT conname FROM pg_constraint "
                            + "WHERE contype = 'u' AND conrelid IN ("
                            + "'orders'::regclass, 'order_items'::regclass, 'order_status_history'::regclass) "
                            + "ORDER BY conname");
            assertThat(uniqueConstraints).containsExactly("uq_orders_customer_idempotency");

            List<String> checkConstraints = querySingleColumn(
                    connection,
                    "SELECT conname FROM pg_constraint "
                            + "WHERE contype = 'c' AND conrelid IN ("
                            + "'orders'::regclass, 'order_items'::regclass, 'order_status_history'::regclass) "
                            + "ORDER BY conname");
            assertThat(checkConstraints).containsExactly(
                    "chk_order_items_item_name_not_blank",
                    "chk_order_items_line_total_non_negative",
                    "chk_order_items_quantity_positive",
                    "chk_order_items_unit_price_non_negative",
                    "chk_order_status_history_from_status",
                    "chk_order_status_history_to_status",
                    "chk_orders_currency_inr",
                    "chk_orders_delivery_latitude",
                    "chk_orders_delivery_longitude",
                    "chk_orders_idempotency_key_not_blank",
                    "chk_orders_payment_status",
                    "chk_orders_request_fingerprint_not_blank",
                    "chk_orders_status",
                    "chk_orders_total_amount_non_negative");

            List<String> indexes = querySingleColumn(
                    connection,
                    "SELECT indexname FROM pg_indexes "
                            + "WHERE schemaname = 'public' "
                            + "AND tablename IN ('orders', 'order_items', 'order_status_history') "
                            + "AND indexname LIKE 'idx_%' "
                            + "ORDER BY indexname");
            assertThat(indexes).containsExactly(
                    "idx_order_items_order_id",
                    "idx_order_status_history_order_occurred_at",
                    "idx_orders_customer_created_at",
                    "idx_orders_restaurant_status",
                    "idx_orders_status_created_at");
        }
    }

    @Test
    @Order(3)
    void enforcesAllOrderConstraintsInsideRolledBackTransaction() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                UUID customerUserId1 = UUID.randomUUID();
                UUID customerUserId2 = UUID.randomUUID();
                UUID restaurantUserId = UUID.randomUUID();
                UUID actorUserId = UUID.randomUUID();

                UUID customerId1 = UUID.randomUUID();
                UUID customerId2 = UUID.randomUUID();
                UUID restaurantId = UUID.randomUUID();
                UUID orderId1 = UUID.randomUUID();
                UUID orderId2 = UUID.randomUUID();

                insertUser(connection, customerUserId1, "c1@example.com", "hash-1", "CUSTOMER");
                insertUser(connection, customerUserId2, "c2@example.com", "hash-2", "CUSTOMER");
                insertUser(connection, restaurantUserId, "rest@example.com", "hash-3", "RESTAURANT");
                insertUser(connection, actorUserId, "admin@example.com", "hash-4", "ADMIN");

                insertCustomer(connection, customerId1, customerUserId1, "Customer One");
                insertCustomer(connection, customerId2, customerUserId2, "Customer Two");
                insertRestaurant(connection, restaurantId, restaurantUserId, "Bistro", 17.385, 78.4867);

                insertOrder(
                        connection, orderId1, customerId1, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("25.00"), 17.40, 78.50,
                        "shared-idem-key", "fp-1");
                insertOrder(
                        connection, orderId2, customerId2, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("18.50"), 17.41, 78.51,
                        "shared-idem-key", "fp-2");

                insertOrderItem(
                        connection, UUID.randomUUID(), orderId1, "Margherita", 2,
                        new BigDecimal("12.50"), new BigDecimal("25.00"));
                insertStatusHistory(connection, UUID.randomUUID(), orderId1, null, "PLACED", null);
                insertStatusHistory(connection, UUID.randomUUID(), orderId1, "PLACED", "ACCEPTED", actorUserId);

                assertSqlState(connection, "23505", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("25.00"), 17.40, 78.50,
                        "shared-idem-key", "fp-dup"));
                assertSqlState(connection, "23514", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("25.00"), 17.40, 78.50,
                        "   ", "fp-blank-key"));
                assertSqlState(connection, "23514", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("25.00"), 17.40, 78.50,
                        "k-blank-fp", "   "));
                assertSqlState(connection, "23514", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "UNKNOWN", "PENDING", new BigDecimal("10.00"), 17.40, 78.50,
                        "k-bad-status", "fp-3"));
                assertSqlState(connection, "23514", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "PLACED", "REFUNDED", new BigDecimal("10.00"), 17.40, 78.50,
                        "k-bad-pay", "fp-4"));
                assertSqlState(connection, "23514", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("-0.01"), 17.40, 78.50,
                        "k-neg-total", "fp-5"));
                assertSqlState(connection, "23514", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("10.00"), 90.1, 78.50,
                        "k-bad-lat", "fp-6"));
                assertSqlState(connection, "23514", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("10.00"), Double.NaN, 78.50,
                        "k-nan-lat", "fp-7"));
                assertSqlState(connection, "23514", () -> insertOrder(
                        connection, UUID.randomUUID(), customerId1, restaurantId,
                        "PLACED", "PENDING", new BigDecimal("10.00"), 17.40, -180.1,
                        "k-bad-lng", "fp-8"));

                assertSqlState(connection, "23514", () -> insertOrderItem(
                        connection, UUID.randomUUID(), orderId1, "   ", 1,
                        new BigDecimal("5.00"), new BigDecimal("5.00")));
                assertSqlState(connection, "23514", () -> insertOrderItem(
                        connection, UUID.randomUUID(), orderId1, "Pasta", 0,
                        new BigDecimal("5.00"), new BigDecimal("0.00")));
                assertSqlState(connection, "23514", () -> insertOrderItem(
                        connection, UUID.randomUUID(), orderId1, "Pasta", 1,
                        new BigDecimal("-1.00"), new BigDecimal("0.00")));
                assertSqlState(connection, "23514", () -> insertOrderItem(
                        connection, UUID.randomUUID(), orderId1, "Pasta", 1,
                        new BigDecimal("5.00"), new BigDecimal("-5.00")));

                assertSqlState(connection, "23514", () -> insertStatusHistory(
                        connection, UUID.randomUUID(), orderId1, "BOGUS", "READY", null));
                assertSqlState(connection, "23514", () -> insertStatusHistory(
                        connection, UUID.randomUUID(), orderId1, "PLACED", "BOGUS", null));

                assertSqlState(connection, "23503", () -> deleteById(connection, "customers", customerId1));
                assertSqlState(connection, "23503", () -> deleteById(connection, "restaurants", restaurantId));
                assertSqlState(connection, "23503", () -> deleteById(connection, "orders", orderId1));
                assertSqlState(connection, "23503", () -> deleteById(connection, "users", actorUserId));
            } finally {
                connection.rollback();
            }

            assertThat(countRows(connection, "order_status_history")).isZero();
            assertThat(countRows(connection, "order_items")).isZero();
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
            String status,
            String paymentStatus,
            BigDecimal totalAmount,
            double deliveryLatitude,
            double deliveryLongitude,
            String idempotencyKey,
            String requestFingerprint) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, "
                        + "total_amount, delivery_latitude, delivery_longitude, "
                        + "idempotency_key, request_fingerprint) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, customerId);
            statement.setObject(3, restaurantId);
            statement.setString(4, status);
            statement.setString(5, paymentStatus);
            statement.setBigDecimal(6, totalAmount);
            statement.setDouble(7, deliveryLatitude);
            statement.setDouble(8, deliveryLongitude);
            statement.setString(9, idempotencyKey);
            statement.setString(10, requestFingerprint);
            statement.executeUpdate();
        }
    }

    private static void insertOrderItem(
            Connection connection,
            UUID id,
            UUID orderId,
            String itemName,
            int quantity,
            BigDecimal unitPrice,
            BigDecimal lineTotal) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO order_items (id, order_id, item_name, quantity, unit_price, line_total) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, orderId);
            statement.setString(3, itemName);
            statement.setInt(4, quantity);
            statement.setBigDecimal(5, unitPrice);
            statement.setBigDecimal(6, lineTotal);
            statement.executeUpdate();
        }
    }

    private static void insertStatusHistory(
            Connection connection,
            UUID id,
            UUID orderId,
            String fromStatus,
            String toStatus,
            UUID changedByUserId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO order_status_history "
                        + "(id, order_id, from_status, to_status, changed_by_user_id) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, orderId);
            if (fromStatus == null) {
                statement.setNull(3, Types.VARCHAR);
            } else {
                statement.setString(3, fromStatus);
            }
            statement.setString(4, toStatus);
            if (changedByUserId == null) {
                statement.setNull(5, Types.OTHER);
            } else {
                statement.setObject(5, changedByUserId);
            }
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
