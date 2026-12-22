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

class DispatchSchemaMigrationTest {

    private static final String DISPATCH_MIGRATION_PATH =
            "db/migration/V4__create_dispatch_schema.sql";

    private static final Pattern CREATE_TABLE_PATTERN = Pattern.compile(
            "create\\s+table\\s+(\\w+)\\s*\\((.*)\\)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern CREATE_INDEX_PATTERN = Pattern.compile(
            "create\\s+(unique\\s+)?index\\s+(\\w+)\\s+on\\s+(\\w+)\\s*\\(([^)]+)\\)(.*)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @Test
    void providesNonEmptyV4DispatchMigrationWithExpectedTablesOnly() throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);

        assertThat(tables.keySet())
                .containsExactly("dispatch_offers", "rider_assignments", "outbox_events");
    }

    @Test
    void definesDispatchOffersTableWithPendingUniquenessExpiryAndHistoryIndexes()
            throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);
        List<IndexDef> indexes = parseIndexes(sql);
        String offersBody = tables.get("dispatch_offers");

        assertThat(offersBody).isNotNull();
        assertThat(offersBody)
                .containsPattern("\\bid\\s+uuid\\s+primary\\s+key\\b")
                .containsPattern("\\border_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\brider_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\bstatus\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bdistance_meters\\s+numeric\\(10,\\s*2\\)\\s+not\\s+null\\b")
                .containsPattern("\\bexpires_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("\\bresponded_at\\s+timestamptz\\b")
                .containsPattern("\\bcreated_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("unique\\s*\\(\\s*id\\s*,\\s*order_id\\s*,\\s*rider_id\\s*\\)")
                .containsPattern("foreign\\s+key\\s*\\(\\s*order_id\\s*\\)\\s*references\\s+orders\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("foreign\\s+key\\s*\\(\\s*rider_id\\s*\\)\\s*references\\s+riders\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("check\\s*\\(\\s*status\\s+in\\s*\\(\\s*'pending'\\s*,\\s*'accepted'\\s*,\\s*'rejected'\\s*,\\s*'expired'\\s*,\\s*'cancelled'\\s*\\)\\s*\\)")
                .containsPattern("check\\s*\\(\\s*distance_meters\\s+between\\s+0\\s+and\\s+99999999\\.99\\s*\\)")
                .containsPattern("check\\s*\\(\\s*expires_at\\s*>\\s*created_at\\s*\\)")
                .doesNotContain("on delete cascade");

        assertThat(offersBody)
                .doesNotMatch(".*\\bresponded_at\\s+timestamptz\\s+not\\s+null\\b.*");

        assertThat(indexes)
                .anySatisfy(index -> {
                    assertThat(index.unique()).isTrue();
                    assertThat(index.table()).isEqualTo("dispatch_offers");
                    assertThat(index.columns()).isEqualTo("order_id");
                    assertThat(index.clause()).contains("where status = 'pending'");
                })
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("dispatch_offers");
                    assertThat(index.columns()).isEqualTo("rider_id, status");
                })
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("dispatch_offers");
                    assertThat(index.columns()).isEqualTo("status, expires_at");
                })
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("dispatch_offers");
                    assertThat(index.columns()).isEqualTo("order_id, rider_id");
                });
    }

    @Test
    void definesRiderAssignmentsTablePreventingDuplicateActiveAssignments() throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);
        List<IndexDef> indexes = parseIndexes(sql);
        String assignmentsBody = tables.get("rider_assignments");

        assertThat(assignmentsBody).isNotNull();
        assertThat(assignmentsBody)
                .containsPattern("\\bid\\s+uuid\\s+primary\\s+key\\b")
                .containsPattern("\\border_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\brider_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\boffer_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\bstatus\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bassigned_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("\\breleased_at\\s+timestamptz\\b")
                .containsPattern("unique\\s*\\(\\s*offer_id\\s*\\)")
                .containsPattern("foreign\\s+key\\s*\\(\\s*order_id\\s*\\)\\s*references\\s+orders\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("foreign\\s+key\\s*\\(\\s*rider_id\\s*\\)\\s*references\\s+riders\\s*\\(\\s*id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("foreign\\s+key\\s*\\(\\s*offer_id\\s*,\\s*order_id\\s*,\\s*rider_id\\s*\\)\\s*references\\s+dispatch_offers\\s*\\(\\s*id\\s*,\\s*order_id\\s*,\\s*rider_id\\s*\\)\\s+on\\s+delete\\s+restrict")
                .containsPattern("check\\s*\\(\\s*status\\s+in\\s*\\(\\s*'active'\\s*,\\s*'completed'\\s*,\\s*'cancelled'\\s*\\)\\s*\\)")
                .containsPattern("check\\s*\\(\\s*released_at\\s+is\\s+null\\s+or\\s+released_at\\s*>=\\s*assigned_at\\s*\\)")
                .doesNotContain("on delete cascade");

        assertThat(assignmentsBody)
                .doesNotMatch(".*\\breleased_at\\s+timestamptz\\s+not\\s+null\\b.*");

        assertThat(indexes)
                .anySatisfy(index -> {
                    assertThat(index.unique()).isTrue();
                    assertThat(index.table()).isEqualTo("rider_assignments");
                    assertThat(index.columns()).isEqualTo("order_id");
                    assertThat(index.clause()).contains("where status = 'active'");
                })
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("rider_assignments");
                    assertThat(index.columns()).isEqualTo("rider_id, status");
                });
    }

    @Test
    void definesOutboxEventsTableForIdempotentClaimingAndRetries() throws IOException {
        String sql = loadMigrationSql();
        Map<String, String> tables = parseTables(sql);
        List<IndexDef> indexes = parseIndexes(sql);
        String outboxBody = tables.get("outbox_events");

        assertThat(outboxBody).isNotNull();
        assertThat(outboxBody)
                .containsPattern("\\bid\\s+uuid\\s+primary\\s+key\\b")
                .containsPattern("\\baggregate_type\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\baggregate_id\\s+uuid\\s+not\\s+null\\b")
                .containsPattern("\\bevent_type\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\bpayload\\s+jsonb\\s+not\\s+null\\b")
                .containsPattern("\\bstatus\\s+varchar\\(\\d+\\)\\s+not\\s+null\\b")
                .containsPattern("\\battempts\\s+integer\\s+not\\s+null\\b")
                .containsPattern("\\bnext_attempt_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("\\blocked_at\\s+timestamptz\\b")
                .containsPattern("\\blocked_by\\s+varchar\\(\\d+\\)")
                .containsPattern("\\blast_error\\s+varchar\\(\\d+\\)")
                .containsPattern("\\bcreated_at\\s+timestamptz\\s+not\\s+null\\b")
                .containsPattern("\\bpublished_at\\s+timestamptz\\b")
                .containsPattern("unique\\s*\\(\\s*aggregate_type\\s*,\\s*aggregate_id\\s*,\\s*event_type\\s*\\)")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*aggregate_type\\s*\\)\\s*<>\\s*''\\s*\\)")
                .containsPattern("check\\s*\\(\\s*btrim\\s*\\(\\s*event_type\\s*\\)\\s*<>\\s*''\\s*\\)")
                .containsPattern("check\\s*\\(\\s*status\\s+in\\s*\\(\\s*'pending'\\s*,\\s*'processing'\\s*,\\s*'published'\\s*,\\s*'failed'\\s*\\)\\s*\\)")
                .containsPattern("check\\s*\\(\\s*attempts\\s*>=\\s*0\\s*\\)")
                .doesNotContain("on delete cascade");

        assertThat(outboxBody)
                .doesNotMatch(".*\\blocked_at\\s+timestamptz\\s+not\\s+null\\b.*")
                .doesNotMatch(".*\\bpublished_at\\s+timestamptz\\s+not\\s+null\\b.*");

        assertThat(indexes)
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("outbox_events");
                    assertThat(index.columns()).isEqualTo("status, next_attempt_at");
                })
                .anySatisfy(index -> {
                    assertThat(index.table()).isEqualTo("outbox_events");
                    assertThat(index.columns()).isEqualTo("aggregate_type, aggregate_id");
                });
    }

    private String loadMigrationSql() throws IOException {
        ClassPathResource migration = new ClassPathResource(DISPATCH_MIGRATION_PATH);
        assertThat(migration.exists())
                .as("Expected Flyway migration %s to exist on classpath", DISPATCH_MIGRATION_PATH)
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
