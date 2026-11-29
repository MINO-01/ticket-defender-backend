package com.ticket.defender_core.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs only against the disposable CI MySQL schema, never a user database. */
@EnabledIfEnvironmentVariable(named = "TD_ISSUE32_MYSQL_URL", matches = "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/td_issue32_(ci|bl01|minio_ci).*" )
class BulkLedgerImportMigrationMySqlTest {
    @Test
    void additiveMigrationEnforcesJobScopeAndErrorConstraints() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("TD_ISSUE32_MYSQL_URL"), System.getenv("TD_ISSUE32_MYSQL_USER"), System.getenv("TD_ISSUE32_MYSQL_PASSWORD"));
        source.setDriverClassName("com.mysql.cj.jdbc.Driver"); JdbcTemplate jdbc = new JdbcTemplate(source);
        try (Connection connection = source.getConnection()) {
            jdbc.execute("set foreign_key_checks=0");
            jdbc.execute("drop table if exists td_bulk_ledger_publication_outbox"); jdbc.execute("drop table if exists td_bulk_ledger_publication_history"); jdbc.execute("drop table if exists td_bulk_ledger_publications");
            jdbc.execute("drop table if exists td_bulk_ledger_publication_heads"); jdbc.execute("drop table if exists td_bulk_ledger_change_events"); jdbc.execute("drop table if exists td_bulk_ledger_ticket_versions"); jdbc.execute("drop table if exists td_bulk_ledger_versions"); jdbc.execute("drop table if exists td_bulk_ledger_candidate_imports");
            jdbc.execute("drop table if exists td_bulk_import_upload_deletions");
            jdbc.execute("drop table if exists td_bulk_import_supplier_scopes");
            jdbc.execute("drop table if exists td_bulk_import_staging_rows"); jdbc.execute("drop table if exists td_bulk_import_errors"); jdbc.execute("drop table if exists td_bulk_import_scopes"); jdbc.execute("drop table if exists td_bulk_import_jobs");
            jdbc.execute("set foreign_key_checks=1");
            dropSupplierPerformanceColumnsFromGeneratedCurrentSchema(jdbc);
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/bulk-ledger-import-bl01-migration.sql"));
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/bulk-ledger-import-bl02-staging-migration.sql"));
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/bulk-ledger-import-bl03-candidate-migration.sql"));
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/bulk-ledger-import-bl04-candidate-recovery-migration.sql"));
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/bulk-ledger-import-bl05-publication-migration.sql"));
            // v3 원본 신호 스테이징 컬럼과 업로드 삭제 기록은 BL-05 다음에 적용합니다.
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/bulk-ledger-import-v3-raw-signal-migration.sql"));
            // 코드 기반 범위 등록과 v3 원장 선택 열은 기존 bulk-ledger 스키마 다음에 추가합니다.
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/supplier-code-and-v3-fields-migration.sql"));
            // 이전 FULL_SNAPSHOT 행은 cursor_end가 있지만 source_sequence_end가 없을 수 있습니다.
            String legacyTenant = UUID.randomUUID().toString(), legacyMember = UUID.randomUUID().toString();
            jdbc.update("insert into tenants(id,name,status) values(?,?,'ACTIVE')", legacyTenant, "synthetic legacy snapshot tenant");
            jdbc.update("insert into memberships(id,tenant_id,subject,status) values(?,?,?,'ACTIVE')", legacyMember, legacyTenant, "legacy-" + legacyMember);
            String legacyJob = job(jdbc, legacyTenant, legacyMember, "SYNTHETIC", "legacy-snapshot-batch", "v2", "FULL_SNAPSHOT", 1);
            jdbc.update("insert into td_bulk_import_supplier_scopes(id,job_id,tenant_id,source_event_code,source_performance_code,event_title,performance_starts_at,scope_as_of,declared_row_count,cursor_end) values(?,?,?,?,?,?,?,?,1,?)",
                    UUID.randomUUID().toString(), legacyJob, legacyTenant, "legacy-event", "legacy-performance", "synthetic legacy snapshot",
                    java.sql.Timestamp.valueOf("2026-12-01 00:00:00"), java.sql.Timestamp.valueOf("2026-11-01 00:00:00"), "legacy-cursor");
            // New FULL_SNAPSHOT writes store sourceSequenceEnd only and retain compatible legacy rows.
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("docs/database/bulk-ledger-import-bl07-snapshot-checkpoint-migration.sql"));
            assertThat(jdbc.queryForObject("select count(*) from td_bulk_import_supplier_scopes where job_id=?", Integer.class, legacyJob)).isEqualTo(1);
            jdbc.update("delete from td_bulk_import_jobs where id=?", legacyJob);
            jdbc.update("delete from memberships where id=?", legacyMember);
            jdbc.update("delete from tenants where id=?", legacyTenant);
        }
        assertAsciiBinaryUuidColumn(jdbc, "td_bulk_import_jobs", "tenant_id");
        assertAsciiBinaryUuidColumn(jdbc, "td_bulk_import_jobs", "created_by_membership_id");
        assertAsciiBinaryUuidColumn(jdbc, "td_bulk_import_scopes", "performance_id");
        assertAsciiBinaryUuidColumn(jdbc, "td_bulk_ledger_versions", "performance_id");
        assertThat(jdbc.queryForObject("select count(*) from information_schema.columns where table_schema=database() and table_name='td_bulk_import_jobs' and column_name='scope_key_type'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from information_schema.columns where table_schema=database() and table_name='verified_performances' and column_name='supplier_per_account_limit'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from information_schema.columns where table_schema=database() and table_name='td_bulk_ledger_ticket_versions' and column_name='cancelled_at'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from information_schema.table_constraints where table_schema=database() and table_name='td_bulk_import_supplier_scopes' and constraint_type='CHECK'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from information_schema.table_constraints where table_schema=database() and table_name='verified_performances' and constraint_name='chk_verified_performance_supplier_limit' and constraint_type='CHECK'", Integer.class)).isEqualTo(1);
        String tenant = UUID.randomUUID().toString(), event = UUID.randomUUID().toString(), member = UUID.randomUUID().toString(), performance = UUID.randomUUID().toString();
        jdbc.update("insert into tenants(id,name,status) values(?,?,'ACTIVE')", tenant, "synthetic bulk tenant");
        jdbc.update("insert into events(id,tenant_id,external_event_ref,name,status,public_intake_enabled) values(?,?,?,?,'ACTIVE',b'0')", event, tenant, "bulk-" + event, "synthetic bulk event");
        jdbc.update("insert into memberships(id,tenant_id,subject,status) values(?,?,?,'ACTIVE')", member, tenant, "bulk-" + member);
        jdbc.update("insert into verified_performances(id,tenant_id,event_id,performance_ref,status,verification_basis,source_version,verified_by_membership_id,revision,verified_at,row_version) values(?,?,?,?,'ACTIVE','basis','v1',?,1,utc_timestamp(6),0)", performance, tenant, event, "p-" + performance, member);
        String job = job(jdbc, tenant, member, "SYNTHETIC", "batch-1", "v1", "FULL_SNAPSHOT", 1);
        scope(jdbc, job, tenant, event, performance, "2026-11-01 00:00:00", null, null, 1);
        String supplierScope = "insert into td_bulk_import_supplier_scopes(id,job_id,tenant_id,source_event_code,source_performance_code,event_title,performance_starts_at,per_account_limit,scope_as_of,declared_row_count,cursor_end,source_sequence_end) values(?,?,?,?,?,?,?,3,?,1,?,1)";
        jdbc.update(supplierScope, UUID.randomUUID().toString(), job, tenant, "supplier-event-" + UUID.randomUUID(),
                "supplier-performance-" + UUID.randomUUID(), "synthetic snapshot", java.sql.Timestamp.valueOf("2026-12-01 00:00:00"),
                java.sql.Timestamp.valueOf("2026-11-01 00:00:00"), "snapshot-cursor-1");
        assertThatThrownBy(() -> jdbc.update("insert into td_bulk_import_supplier_scopes(id,job_id,tenant_id,source_event_code,source_performance_code,event_title,performance_starts_at,per_account_limit,scope_as_of,declared_row_count,cursor_end,source_sequence_start,source_sequence_end) values(?,?,?,?,?,?,?,3,?,1,?,0,1)",
                UUID.randomUUID().toString(), job, tenant, "invalid-event-" + UUID.randomUUID(), "invalid-performance-" + UUID.randomUUID(),
                "synthetic snapshot", java.sql.Timestamp.valueOf("2026-12-01 00:00:00"), java.sql.Timestamp.valueOf("2026-11-01 00:00:00"),
                "snapshot-cursor-invalid")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> job(jdbc, tenant, member, "SYNTHETIC", "batch-1", "v1", "FULL_SNAPSHOT", 1)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> scope(jdbc, job, tenant, event, performance, "2026-11-01 00:00:00", null, null, 1)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> scope(jdbc, job, UUID.randomUUID().toString(), event, performance, "2026-11-01 00:00:00", null, null, 1)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("insert into td_bulk_import_errors(id,job_id,sequence_no,code,created_at) values(?,?,?,'CODE',utc_timestamp(6))", UUID.randomUUID().toString(), job, -1)).isInstanceOf(DataAccessException.class);
        assertThat(jdbc.queryForObject("select count(*) from td_bulk_import_jobs", Integer.class)).isEqualTo(1);
        jdbc.update("update td_bulk_import_jobs set upload_object_key_digest=?, upload_object_version=?, status='UPLOADED' where id=?", "b".repeat(64), "version-1", job);
        jdbc.update("insert into td_bulk_import_staging_rows(id,import_id,tenant_id,event_id,performance_id,source_row_no,reservation_reference_hmac,ticket_reference_hmac,hmac_key_version,ticket_quantity,row_digest) values(?,?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(), job, tenant, event, performance, 2, "a".repeat(64), "b".repeat(64), "v1", 1, "c".repeat(64));
        assertThatThrownBy(() -> jdbc.update("insert into td_bulk_import_staging_rows(id,import_id,tenant_id,event_id,performance_id,source_row_no,reservation_reference_hmac,ticket_reference_hmac,hmac_key_version,ticket_quantity,row_digest) values(?,?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(), job, tenant, event, performance, 2, "a".repeat(64), "b".repeat(64), "v1", 1, "d".repeat(64))).isInstanceOf(DataAccessException.class);

        // v3 신호 컬럼은 nullable이고 출처 표시는 토큰과 함께만 저장됩니다.
        String v3Insert = "insert into td_bulk_import_staging_rows(id,import_id,tenant_id,event_id,performance_id,source_row_no,reservation_reference_hmac,ticket_reference_hmac,hmac_key_version,ticket_quantity,row_digest,ip_hmac,ip_network_type,ip_network_type_source,phone_hmac,phone_source) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        jdbc.update(v3Insert, UUID.randomUUID().toString(), job, tenant, event, performance, 3, "a".repeat(64), "c".repeat(64), "v1", 1, "e".repeat(64),
                "f".repeat(64), "UNKNOWN", "UNKNOWN", "1".repeat(64), "RECIPIENT");
        assertThatThrownBy(() -> jdbc.update(v3Insert, UUID.randomUUID().toString(), job, tenant, event, performance, 4, "a".repeat(64), "d".repeat(64), "v1", 1, "f".repeat(64),
                null, "UNKNOWN", "UNKNOWN", null, null)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update(v3Insert, UUID.randomUUID().toString(), job, tenant, event, performance, 5, "a".repeat(64), "2".repeat(64), "v1", 1, "3".repeat(64),
                null, null, null, null, "MEMBER")).isInstanceOf(DataAccessException.class);
        String deletion = "insert into td_bulk_import_upload_deletions(import_id,tenant_id,status,attempt_count,trigger_reason,last_failure_code,deleted_at,created_at,updated_at) values(?,?,?,?,?,?,?,utc_timestamp(6),utc_timestamp(6))";
        assertThatThrownBy(() -> jdbc.update(deletion, job, tenant, "FAILED", 3, "STAGING_COMPLETED", null, null)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update(deletion, job, tenant, "DELETED", 1, "STAGING_COMPLETED", null, null)).isInstanceOf(DataAccessException.class);
        jdbc.update(deletion, job, tenant, "FAILED", 3, "STAGING_COMPLETED", "UPLOAD_DELETE_UNAVAILABLE", null);
        assertThat(jdbc.queryForObject("select count(*) from td_bulk_import_upload_deletions where status='FAILED' and attempt_count>=3", Integer.class)).isEqualTo(1);
        jdbc.update("delete from td_bulk_import_upload_deletions where import_id=?", job);
    }

    private static void assertAsciiBinaryUuidColumn(JdbcTemplate jdbc, String table, String column) {
        Map<String, Object> definition = jdbc.queryForMap("""
                select character_set_name, collation_name, character_maximum_length
                from information_schema.columns
                where table_schema = database() and table_name = ? and column_name = ?
                """, table, column);
        assertThat(definition.get("character_set_name")).isEqualTo("ascii");
        assertThat(definition.get("collation_name")).isEqualTo("ascii_bin");
        assertThat(((Number) definition.get("character_maximum_length")).intValue()).isEqualTo(36);
    }

    private static void dropSupplierPerformanceColumnsFromGeneratedCurrentSchema(JdbcTemplate jdbc) {
        Integer checkCount = jdbc.queryForObject("select count(*) from information_schema.table_constraints "
                + "where table_schema=database() and table_name='verified_performances' "
                + "and constraint_name='chk_verified_performance_supplier_limit' and constraint_type='CHECK'", Integer.class);
        if (checkCount != null && checkCount > 0)
            jdbc.execute("alter table verified_performances drop check chk_verified_performance_supplier_limit");
        for (String column : List.of("performance_starts_at", "supplier_per_account_limit")) {
            Integer columnCount = jdbc.queryForObject("select count(*) from information_schema.columns "
                    + "where table_schema=database() and table_name='verified_performances' and column_name=?",
                    Integer.class, column);
            if (columnCount != null && columnCount > 0)
                jdbc.execute("alter table verified_performances drop column " + column);
        }
    }

    private static String job(JdbcTemplate jdbc, String tenant, String member, String source, String batch, String schema, String mode, long rows) {
        String id = UUID.randomUUID().toString();
        jdbc.update("insert into td_bulk_import_jobs(id,tenant_id,created_by_membership_id,idempotency_key_digest,request_digest,schema_version,source_system,source_batch_id,mode,format,declared_object_sha256,declared_file_bytes,declared_row_count,complete_snapshot,status,processed_row_count,accepted_row_count,rejected_row_count,attempt_count,fence_token,created_at,updated_at,row_version) values(?,?,?,?,'r',?,?,?,?,'CSV',?,0,?,1,'CREATED',0,0,0,0,0,utc_timestamp(6),utc_timestamp(6),0)", id, tenant, member, UUID.randomUUID().toString().replace("-", "") + "0".repeat(32), schema, source, batch, mode, "a".repeat(64), rows);
        return id;
    }
    private static void scope(JdbcTemplate jdbc, String job, String tenant, String event, String performance, String asOf, String start, String end, long rows) {
        jdbc.update("insert into td_bulk_import_scopes(id,job_id,tenant_id,event_id,performance_id,scope_as_of,declared_row_count,cursor_start,cursor_end) values(?,?,?,?,?,?,?,?,?)", UUID.randomUUID().toString(), job, tenant, event, performance, asOf, rows, start, end);
    }
}
