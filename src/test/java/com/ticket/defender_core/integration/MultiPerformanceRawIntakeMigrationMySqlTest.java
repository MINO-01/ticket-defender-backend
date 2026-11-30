package com.ticket.defender_core.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import com.ticket.defender_core.application.service.MultiEventInvestigationService;

import java.sql.Connection;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 원본 신호 출처 컬럼과 다회차 점수 버전 migration을 MEI artifact 체인 다음에 적용합니다.
 * 같은 일회용 CI DB에서 Data의 ip_window_token과 백엔드 IP 시간창 SQL 구간이 같은지도 경계 시각 벡터로 확인합니다.
 */
@EnabledIfEnvironmentVariable(named = "TD_ISSUE32_MYSQL_URL",
        matches = "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/td_issue32_(ci|bl01).*")
class MultiPerformanceRawIntakeMigrationMySqlTest {
    private static final String[] MIGRATIONS = {
            "bulk-ledger-track1-signal-source-migration.sql",
            "multi-event-multi-performance-migration.sql",
            "multi-event-exp3-e1-candidate-migration.sql",
            "multi-event-exp3-e2-candidate-link-migration.sql",
            "multi-event-exp3-feature-stage-migration.sql"
    };

    /** Data의 int(purchased_at.timestamp()) // 600 으로 계산한 기대 구간입니다. */
    private static final Map<String, Long> BOUNDARY_VECTORS = Map.of(
            "2026-01-01 00:09:59.999999", 2_945_376L,
            "2026-01-01 00:10:00.000000", 2_945_377L,
            "2026-01-01 00:19:59.000000", 2_945_377L,
            "2026-01-01 00:20:00.000000", 2_945_378L,
            "1970-01-01 00:09:59.000000", 0L,
            "2026-11-25 23:59:59.500000", 2_992_751L);

    @Test
    void appliesSignalSourceAndMultiPerformanceConstraintsAfterTheMeiChain() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("TD_ISSUE32_MYSQL_URL"),
                System.getenv("TD_ISSUE32_MYSQL_USER"), System.getenv("TD_ISSUE32_MYSQL_PASSWORD"));
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        try (Connection connection = source.getConnection()) {
            for (String migration : MIGRATIONS)
                ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/" + migration));
        }
        for (String column : new String[] {"phone_source", "ip_network_type_source"}) {
            assertThat(jdbc.queryForObject("select is_nullable from information_schema.columns where table_schema=database() and table_name='td_bulk_ledger_track1_ticket_signals' and column_name=?",
                    String.class, column)).isEqualTo("YES");
        }
        assertThat(checkClause(jdbc, "td_bulk_ledger_track1_ticket_signals", "chk_td_bl06_signal_sources")).contains("RECIPIENT", "DECLARED");
        assertThat(checkClause(jdbc, "td_multi_event_investigation_runs", "chk_mei_run_state"))
                .contains("score-v2-exp2-multi-performance-recurrence", "score-v2-exp2-multi-event-recurrence");
        assertThat(checkClause(jdbc, "td_multi_event_investigation_candidates", "chk_mei_candidate_values"))
                .containsPattern("distinct_event_count`?\\s*>=\\s*1")
                // E1 후보만 단일 회차를 허용하고 그 외 후보는 회차 2개와 검증 관계 1개를 유지합니다.
                .containsPattern("distinct_performance_count`?\\s*>=\\s*2")
                .containsPattern("verified_relationship_count`?\\s*>=\\s*1")
                .contains("REBOOK_CHAIN");
        // 후보 구성원 출처 확인 SQL은 mock 테스트로는 구문을 확인할 수 없어 실제 MySQL에서 두 변형을 실행합니다.
        var start = java.sql.Timestamp.valueOf("2026-01-01 00:00:00");
        var end = java.sql.Timestamp.valueOf("2026-01-02 00:00:00");
        assertThat(jdbc.queryForObject(MultiEventInvestigationService.accountsExistSql(false), Integer.class,
                "[]", "[]", start, end)).isZero();
        assertThat(jdbc.queryForObject(MultiEventInvestigationService.accountsExistSql(true), Integer.class,
                "[]", "[]", start, end, start, end, "synthetic-key-v1")).isZero();
        // IP 시간창 공유 확인 SQL도 text block 연결 결과가 실제 MySQL 구문인지 실행해 확인합니다.
        String missing = "00000000-0000-4000-8000-000000000999";
        assertThat(jdbc.queryForObject(MultiEventInvestigationService.ipWindowSignalSharedSql(), Integer.class,
                missing, missing, missing, "multi-" + "0".repeat(64), start, end, missing, "RESIDENTIAL")).isZero();
        // exp3 예약 시각 2중 시간창 변형도 같은 인자 수로 실행되는지 확인합니다.
        assertThat(jdbc.queryForObject(MultiEventInvestigationService.ipWindowSignalSharedSql(true), Integer.class,
                missing, missing, missing, "multi-" + "0".repeat(64), start, end, missing, "RESIDENTIAL")).isZero();
        // 평가 전용 exp3 기능 단계는 등록된 projection과만 짝지을 수 있습니다.
        assertThat(checkClause(jdbc, "td_multi_event_investigation_runs", "chk_mei_run_state"))
                .contains("projection-v3-exp3-e1-ipwindow-purchase-0offset", "projection-v3-exp3-e1-e2-ipwindow-purchase-0offset",
                        "E1_E2_E3", "EXP2");
        // E2 링크 표는 자격 통과 방향만 받고 자기 참조와 알 수 없는 근거를 거절합니다.
        assertThat(checkClause(jdbc, "td_multi_event_investigation_resource_links", "chk_mei_resource_link_values"))
                .contains("MULTI_TYPE_SHARED", "SINGLE_TYPE_VERIFIED_Q").doesNotContain("NOT_QUALIFIED");
        // E2 P0와 자원 재검증 SQL도 text block 연결 결과를 실제 MySQL에서 같은 인자 수로 실행합니다.
        String candidate = "multi-" + "0".repeat(64);
        assertThat(jdbc.queryForList(MultiEventInvestigationService.resourceContinuityP0Sql(), String.class,
                missing, missing, start, end)).isEmpty();
        assertThat(jdbc.queryForList(MultiEventInvestigationService.resourceContinuityTokenSql("device_id_hash"), String.class,
                missing, missing, missing, candidate, start, end, missing, start, end)).isEmpty();
        assertThat(jdbc.queryForList(MultiEventInvestigationService.resourceContinuityTokenSql("refund_account_hash"), String.class,
                missing, missing, missing, candidate, start, end, missing, missing, missing, "SUPPLIER", end, end, end, end, end)).isEmpty();
    }

    @Test
    void ipWindowBucketSqlMatchesTheDataTokenBoundaryVectors() {
        var source = new DriverManagerDataSource(System.getenv("TD_ISSUE32_MYSQL_URL"),
                System.getenv("TD_ISSUE32_MYSQL_USER"), System.getenv("TD_ISSUE32_MYSQL_PASSWORD"));
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        // 세션 시간대가 달라도 DATETIME 기반 구간은 바뀌지 않아야 합니다.
        for (String zone : new String[] {"+00:00", "+09:00"}) {
            jdbc.execute("set time_zone='" + zone + "'");
            for (var vector : BOUNDARY_VECTORS.entrySet()) {
                String expression = MultiEventInvestigationService.IP_WINDOW_BUCKET_SQL.formatted("cast(? as datetime(6))");
                Long bucket = jdbc.queryForObject("select " + expression, Long.class, vector.getKey());
                assertThat(bucket).as(vector.getKey() + " " + zone).isEqualTo(vector.getValue());
            }
        }
    }

    private static String checkClause(JdbcTemplate jdbc, String table, String constraint) {
        return jdbc.queryForObject("""
                select c.check_clause from information_schema.check_constraints c
                join information_schema.table_constraints t on t.constraint_schema=c.constraint_schema and t.constraint_name=c.constraint_name
                where c.constraint_schema=database() and t.table_name=? and c.constraint_name=?
                """, String.class, table, constraint);
    }
}
