-- exp3 사전등록은 유효한 E1 재예매 관계 하나로 두 계정 후보를 허용합니다.
-- 적용 순서: multi-event-exp3-score-version-migration.sql 다음.
-- E1 근거는 후보 reasons와 availableSignals의 REBOOK_CHAIN으로만 전달되고 회차 간 관계 행은 없을 수 있습니다.
-- REBOOK_CHAIN이 없는 후보(exp2 포함)는 기존과 같이 회차 2개 이상과 검증 관계 1개 이상을 요구합니다.
ALTER TABLE td_multi_event_investigation_candidates
    DROP CHECK chk_mei_candidate_values,
    ADD CONSTRAINT chk_mei_candidate_values CHECK (
        priority_band IN ('HIGH','MEDIUM','LOW') AND investigation_score >= 0 AND investigation_score <= 1
        AND (baseline_max_score IS NULL OR (baseline_max_score >= 0 AND baseline_max_score <= 1))
        AND distinct_account_count >= 2 AND distinct_event_count >= 1
        AND (
            (distinct_performance_count >= 2 AND verified_relationship_count >= 1)
            OR (distinct_performance_count >= 1 AND verified_relationship_count >= 0
                AND available_signals_json IS NOT NULL
                AND JSON_CONTAINS(available_signals_json, '"REBOOK_CHAIN"') = 1)
        )
    );
