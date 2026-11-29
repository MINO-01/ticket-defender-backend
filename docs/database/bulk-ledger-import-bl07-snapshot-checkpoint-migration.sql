-- Align new supplier-scope checkpoint validation with the v2/v3 FULL_SNAPSHOT contract.
-- New API submissions require cursor_end and source_sequence_end; source_sequence_start is CHANGE_FEED-only.
-- Preserve legacy snapshots that already stored cursor_end without a source sequence end.
ALTER TABLE td_bulk_import_supplier_scopes DROP CHECK chk_td_bulk_supplier_scope_values;
ALTER TABLE td_bulk_import_supplier_scopes ADD CONSTRAINT chk_td_bulk_supplier_scope_values CHECK (
    declared_row_count >= 0 AND (per_account_limit IS NULL OR per_account_limit > 0)
    AND ((event_id IS NULL AND performance_id IS NULL) OR (event_id IS NOT NULL AND performance_id IS NOT NULL))
    AND (
        (scope_as_of IS NOT NULL AND cursor_start IS NULL
            AND ((cursor_end IS NULL AND source_sequence_start IS NULL AND source_sequence_end IS NULL)
              OR (cursor_end IS NOT NULL AND source_sequence_start IS NULL
                  AND (source_sequence_end IS NULL OR source_sequence_end >= 0)))
        OR (scope_as_of IS NULL AND cursor_start IS NOT NULL AND cursor_end IS NOT NULL
            AND ((source_sequence_start IS NULL AND source_sequence_end IS NULL)
              OR (source_sequence_start IS NOT NULL AND source_sequence_end IS NOT NULL
                  AND source_sequence_start >= 0 AND source_sequence_end >= source_sequence_start)))
    )
);
