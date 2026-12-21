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

class PaymentSchemaMigrationTest {

    private static final String PAYMENT_MIGRATION_PATH =
            "db/migration/V3__create_payment_schema.sql";

    private static final Pattern CREATE_TABLE_PATTERN = Pattern.compile(
            "create\\s+table\\s+(\\w+)\\s*\\((.*)\\)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern CREATE_INDEX_PATTERN = Pattern.compile(
            "create\\s+(unique\\s+)?index\\s+(\\w+)\\s+on\\s+(\\w+)\\s*\\(([^)]+)\\)(.*)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @Test
    void providesNonEmptyV3PaymentMigrationWithExpectedTablesOnly() throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);

        assertThat(tables.keySet())
                .containsExactly("payments", "payment_webhook_events");
    }

    @Test
    void definesPaymentsTableWithConstraintsPartialUniqueIndexesAndNoSensitiveFields()
            throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);
        List<IndexDef> indexes = parseIndexes(sql);
        String paymentsBody = tables.get("payments");

        assertThat(paymentsBody).isNotNull();
        assertThat(paymentsBody)
                .containsPattern("\\bid\\s+uuid\\s+primary\\s+key\\b")
                .containsPattern("\\border_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\bprovider\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bprovider_reference\\s+varchar\\(\\d+\\)")
                .containsPattern("\\bamount\\s+numeric\\(12,\\s*2\\)\\s+not\\s+null\\b")
                .containsPattern("\\bcurrency\\s+char\\(3\\)\\s+not\\s+null\\b")
                .containsPattern("\\bstatus\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bcreated_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("\\bupdated_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("foreign\\s+key\\s*\\(\\s*order_id\\s*\\)\\s*references\\s+orders\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*provider\\s*\\)\\s*<>\\s*''\\s*\\)")
                .containsPattern("check\\s*\\(\\s*amount\\s*>=\\s*0\\s*\\)")
                .containsPattern("check\\s*\\(\\s*status\\s+in\\s*\\(\\s*'pending'\\s*,\\s*'succeeded'\\s*,\\s*'failed'\\s*\\)\\s*\\)")
                .doesNotContain("on delete cascade")
                .doesNotContain("card_number")
                .doesNotContain("cvv")
                .doesNotContain("secret");

        assertThat(paymentsBody)
                .doesNotMatch(".*\\bprovider_reference\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b.*");

        assertThat(indexes)
                .anySatisfy(index -> {
                    assertThat(index.unique()).isTrue();
                    assertThat(index.table()).isEqualTo("payments");
                    assertThat(index.columns()).isEqualTo("order_id");
                    assertThat(index.clause()).contains("where status = 'succeeded'");
                })
                .anySatisfy(index -> {
                    assertThat(index.unique()).isTrue();
                    assertThat(index.table()).isEqualTo("payments");
                    assertThat(index.columns()).isEqualTo("provider, provider_reference");
                    assertThat(index.clause()).contains("where provider_reference is not null");
                })
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("payments");
                    assertThat(index.columns()).isEqualTo("order_id");
                    assertThat(index.unique()).isFalse();
                });
    }

    @Test
    void definesPaymentWebhookEventsTableWithProviderScopedIdempotencyAndSafePayloadHash()
            throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);
        List<IndexDef> indexes = parseIndexes(sql);
        String webhookBody = tables.get("payment_webhook_events");

        assertThat(webhookBody).isNotNull();
        assertThat(webhookBody)
                .containsPattern("\\bid\\s+uuid\\s+primary\\s+key\\b")
                .containsPattern("\\bprovider\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bevent_id\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bevent_type\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\border_id\\s+uuid\\b")
                .containsPattern("\\bamount\\s+numeric\\(12,\\s*2\\)")
                .containsPattern("\\bpayload_sha256\\s+char\\(64\\)\\s+not\\s+null\\b")
                .containsPattern("\\boutcome\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\breceived_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("\\bprocessed_at\\s+timestamptz\\b")
                .containsPattern("unique\\s*\\(\\s*provider\\s*,\\s*event_id\\s*\\)")
                .containsPattern("foreign\\s+key\\s*\\(\\s*order_id\\s*\\)\\s*references\\s+orders\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*provider\\s*\\)\\s*<>\\s*''\\s*\\)")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*event_id\\s*\\)\\s*<>\\s*''\\s*\\)")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*event_type\\s*\\)\\s*<>\\s*''\\s*\\)")
                .containsPattern("check\\s*\\(\\s*amount\\s+is\\s+null\\s+or\\s+amount\\s*>=\\s*0\\s*\\)")
                .containsPattern("check\\s*\\(\\s*outcome\\s+in\\s*\\(\\s*'received'\\s*,\\s*'processed'\\s*,\\s*'duplicate'\\s*,\\s*'rejected'\\s*\\)\\s*\\)")
                .doesNotContain("on delete cascade")
                .doesNotContain("signature")
                .doesNotContain("secret")
                .doesNotContain("card_number")
                .doesNotContain("cvv");

        assertThat(webhookBody).doesNotMatch(".*\\border_id\\s+uuid\\s+not\\s+null\\b.*");
        assertThat(webhookBody).doesNotMatch(".*\\bprocessed_at\\s+timestamptz\\s+not\\s+null\\b.*");

        assertThat(indexes)
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("payment_webhook_events");
                    assertThat(index.columns()).isEqualTo("order_id");
                });
    }

    private String loadMigrationSql() throws IOException {
        ClassPathResource migration = new ClassPathResource(PAYMENT_MIGRATION_PATH);
        assertThat(migration.exists())
                .as("Expected Flyway migration %s to exist on classpath", PAYMENT_MIGRATION_PATH)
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
                        matcher.group(1) != null,
                        matcher.group(3).toLowerCase(Locale.ROOT),
                        normalizeWhitespace(matcher.group(4)),
                        normalizeWhitespace(matcher.group(5))));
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

    record IndexDef(boolean unique, String table, String columns, String clause) {
    }
}
