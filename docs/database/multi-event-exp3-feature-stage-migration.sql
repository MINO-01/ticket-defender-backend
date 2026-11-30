-- 보충 사전등록 1(태그 exp3-prereg-supplement-1) 1절: 평가 전용 exp3 기능 단계를 run에 기록합니다.
-- 적용 순서: multi-event-exp3-e2-candidate-link-migration.sql 다음. 기존 행은 바꾸지 않습니다.
-- feature_stage가 NULL인 기존 행은 이전 계약 그대로(exp2, 전체 exp3)이며, 새 run은 단계를 항상 기록합니다.
-- 단계와 projection은 고정 대응입니다: E1 -> e1 projection, E1_E2 -> e1-e2 projection, E1_E2_E3 -> 기존 2offset projection.
ALTER TABLE td_multi_event_investigation_runs
    ADD COLUMN feature_stage VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER projection_version,
    DROP CHECK chk_mei_run_state,
    ADD CONSTRAINT chk_mei_run_state CHECK (
        hmac_purpose = 'TRACK1_CONNECTION'
        AND (
            (score_version IN (
                'score-v2-exp2-multi-performance-recurrence',
                'score-v2-exp2-multi-event-recurrence'
            ) AND projection_version = 'projection-v2.2-exp2-ipwindow-softhub'
              AND (feature_stage IS NULL OR feature_stage = 'EXP2'))
            OR (score_version = 'score-v3-exp3-continuity' AND (
                (projection_version = 'projection-v3-exp3-continuity-ipwindow-2offset'
                    AND (feature_stage IS NULL OR feature_stage = 'E1_E2_E3'))
                OR (projection_version = 'projection-v3-exp3-e1-ipwindow-purchase-0offset' AND feature_stage = 'E1')
                OR (projection_version = 'projection-v3-exp3-e1-e2-ipwindow-purchase-0offset' AND feature_stage = 'E1_E2')
            ))
        )
        AND analysis_end_at > analysis_start_at AND analysis_end_at <= analysis_as_of
        AND status IN ('PENDING','RUNNING','DATA_PENDING','RETRYABLE','FAILED','BLOCKED','COMPLETED')
        AND fence_token >= 0 AND attempt_count >= 0 AND row_version >= 0
        AND ((status = 'RUNNING') = (lease_owner IS NOT NULL AND lease_until IS NOT NULL))
        AND ((status = 'COMPLETED') = (completed_at IS NOT NULL))
        AND ((status = 'COMPLETED') = (analysis_algorithm_version IS NOT NULL))
    );
