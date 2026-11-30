-- exp3 E2 자원 연속성의 후보 간 직접 링크를 저장합니다(H8 candidateLinks 입력).
-- 적용 순서: multi-event-exp3-e1-candidate-migration.sql 다음. 추가형이며 기존 행을 바꾸지 않습니다.
-- 한 행은 source 후보의 endpoint가 자격을 통과해 target 후보의 P0 회차를 자기 R3에 더한 방향 하나입니다.
-- 두 유형 이상 공유는 양방향 두 행, 한 유형 공유는 검증 Q 0.95 이상인 endpoint 방향 한 행입니다.
-- 자원 HMAC 값과 계정 참조는 저장하지 않고 공유 유형 이름만 저장합니다. 후보를 합치거나 전이 연결하지 않습니다.
CREATE TABLE td_multi_event_investigation_resource_links (
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_candidate_id CHAR(70) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    target_candidate_id CHAR(70) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    resource_types_json JSON NOT NULL,
    qualification_basis VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
    PRIMARY KEY (run_id, source_candidate_id, target_candidate_id),
    KEY idx_mei_resource_link_target (run_id, target_candidate_id),
    CONSTRAINT fk_mei_resource_link_source FOREIGN KEY (run_id, source_candidate_id)
        REFERENCES td_multi_event_investigation_candidates (run_id, candidate_id),
    CONSTRAINT fk_mei_resource_link_target FOREIGN KEY (run_id, target_candidate_id)
        REFERENCES td_multi_event_investigation_candidates (run_id, candidate_id),
    CONSTRAINT chk_mei_resource_link_values CHECK (
        source_candidate_id <> target_candidate_id
        AND qualification_basis IN ('MULTI_TYPE_SHARED', 'SINGLE_TYPE_VERIFIED_Q')
        AND JSON_TYPE(resource_types_json) = 'ARRAY'
        AND JSON_LENGTH(resource_types_json) BETWEEN 1 AND 4
    )
) ENGINE=InnoDB;
