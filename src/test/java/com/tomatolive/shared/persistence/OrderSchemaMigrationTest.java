package com.tomatolive.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class OrderSchemaMigrationTest {

    private static final String ORDER_MIGRATION_PATH =
            "db/migration/V2__create_order_schema.sql";

    private static final Pattern CREATE_TABLE_PATTERN = Pattern.compile(
            "create\\s+table\\s+(\\w+)\\s*\\((.*)\\)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern CREATE_INDEX_PATTERN = Pattern.compile(
            "create\\s+(?:unique\\s+)?index\\s+(\\w+)\\s+on\\s+(\\w+)\\s*\\(([^)]+)\\)",
            Pattern.CASE_INSENSITIVE);

    @Test
    void providesNonEmptyV2OrderMigrationWithExpectedTablesAndNoPrematureTables() throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);

        assertThat(tables.keySet())
                .containsExactly("orders", "order_items", "order_status_history");
    }

    @Test
    void definesOrdersTableWithIdempotencySeparateStatusesMoneyCoordinatesAndIndexes()
            throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);
        List<IndexDef> indexes = parseIndexes(sql);
        String ordersBody = tables.get("orders");

        assertThat(ordersBody).isNotNull();
        assertThat(ordersBody)
                .containsPattern("\\bid\\s+uuid\\s+primary\\s+key\\b")
                .containsPattern("\\bcustomer_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\brestaurant_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\bstatus\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bpayment_status\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\btotal_amount\\s+numeric\\(12,\\s*2\\)\\s+not\\s+null\\b")
                .containsPattern("\\bdelivery_latitude\\s+double\\s+precision\\s+not\\s+null\\b")
                .containsPattern("\\bdelivery_longitude\\s+double\\s+precision\\s+not\\s+null\\b")
                .containsPattern("\\bidempotency_key\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\brequest_fingerprint\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bcreated_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("\\bupdated_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("foreign\\s+key\\s*\\(\\s*customer_id\\s*\\)\\s*references\\s+customers\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("foreign\\s+key\\s*\\(\\s*restaurant_id\\s*\\)\\s*references\\s+restaurants\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("unique\\s*\\(\\s*customer_id\\s*,\\s*idempotency_key\\s*\\)")
                .containsPattern("check\\s*\\(\\s*total_amount\\s*>=\\s*0\\s*\\)")
                .containsPattern("check\\s*\\(\\s*delivery_latitude\\s+between\\s+-90\\s+and\\s+90\\s*\\)")
                .containsPattern("check\\s*\\(\\s*delivery_longitude\\s+between\\s+-180\\s+and\\s+180\\s*\\)")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*idempotency_key\\s*\\)\\s*<>\\s*''\\s*\\)")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*request_fingerprint\\s*\\)\\s*<>\\s*''\\s*\\)")
                .doesNotContain("on delete cascade");

        assertThat(indexes)
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("orders");
                    assertThat(index.columns()).startsWith("customer_id");
                })
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("orders");
                    assertThat(index.columns()).startsWith("restaurant_id");
                })
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("orders");
                    assertThat(index.columns()).startsWith("status");
                });
    }

    @Test
    void definesOrderItemsTableWithSnapshotsConstraintsAndOrderIndex() throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);
        List<IndexDef> indexes = parseIndexes(sql);
        String itemsBody = tables.get("order_items");

        assertThat(itemsBody).isNotNull();
        assertThat(itemsBody)
                .containsPattern("\\bid\\s+uuid\\s+primary\\s+key\\b")
                .containsPattern("\\border_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\bitem_name\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bquantity\\s+integer\\s+not\\s+null\\b")
                .containsPattern("\\bunit_price\\s+numeric\\(12,\\s*2\\)\\s+not\\s+null\\b")
                .containsPattern("\\bline_total\\s+numeric\\(12,\\s*2\\)\\s+not\\s+null\\b")
                .containsPattern("foreign\\s+key\\s*\\(\\s*order_id\\s*\\)\\s*references\\s+orders\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*item_name\\s*\\)\\s*<>\\s*''\\s*\\)")
                .containsPattern("check\\s*\\(\\s*quantity\\s*>\\s*0\\s*\\)")
                .containsPattern("check\\s*\\(\\s*unit_price\\s*>=\\s*0\\s*\\)")
                .containsPattern("check\\s*\\(\\s*line_total\\s*>=\\s*0\\s*\\)")
                .doesNotContain("references menu")
                .doesNotContain("references catalog")
                .doesNotContain("on delete cascade");

        assertThat(indexes)
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("order_items");
                    assertThat(index.columns()).isEqualTo("order_id");
                });
    }

    @Test
    void definesOrderStatusHistoryTableWithChronologicalIndexAndOptionalUserActor()
            throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);
        List<IndexDef> indexes = parseIndexes(sql);
        String historyBody = tables.get("order_status_history");

        assertThat(historyBody).isNotNull();
        assertThat(historyBody)
                .containsPattern("\\bid\\s+uuid\\s+primary\\s+key\\b")
                .containsPattern("\\border_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\bfrom_status\\s+varchar\\(\\d+\\)")
                .containsPattern("\\bto_status\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\boccurred_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("foreign\\s+key\\s*\\(\\s*order_id\\s*\\)\\s*references\\s+orders\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("foreign\\s+key\\s*\\(\\s*changed_by_user_id\\s*\\)\\s*references\\s+users\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .doesNotContain("on delete cascade");

        assertThat(historyBody).doesNotMatch(".*\\bfrom_status\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b.*");
        assertThat(historyBody).doesNotMatch(".*\\bchanged_by_user_id\\s+uuid\\s+not\\s+null\\b.*");

        assertThat(indexes)
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("order_status_history");
                    assertThat(index.columns()).isEqualTo("order_id, occurred_at");
                });
    }

    private String loadMigrationSql() throws IOException {
        ClassPathResource migration = new ClassPathResource(ORDER_MIGRATION_PATH);
        assertThat(migration.exists())
                .as("Expected Flyway migration %s to exist on classpath", ORDER_MIGRATION_PATH)
                .isTrue();
        String sql = migration.getContentAsString(StandardCharsets.UTF_8);
        assertThat(sql).isNotBlank();
        return sql;
    }

    private Map<String, String> parseTables(String sql) {
        Map<String, String> tables = new LinkedHashMap<>();
        for (String statement : splitStatements(sql)) {
            Matcher matcher = CREATE_TABLE_PATTERN.matcher(statement);
            if (matcher.matches()) {
                tables.put(
                        matcher.group(1).toLowerCase(Locale.ROOT),
                        normalizeWhitespace(matcher.group(2)));
            }
        }
        return tables;
    }

    private List<IndexDef> parseIndexes(String sql) {
        List<IndexDef> indexes = new ArrayList<>();
        for (String statement : splitStatements(sql)) {
            Matcher matcher = CREATE_INDEX_PATTERN.matcher(statement);
            if (matcher.matches()) {
                indexes.add(new IndexDef(
                        matcher.group(2).toLowerCase(Locale.ROOT),
                        normalizeWhitespace(matcher.group(3))));
            }
        }
        return indexes;
    }

    private List<String> splitStatements(String sql) {
        List<String> statements = new ArrayList<>();
        for (String part : sql.split(";")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                statements.add(trimmed);
            }
        }
        return statements;
    }

    private String normalizeWhitespace(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    record IndexDef(String table, String columns) {
    }
}
