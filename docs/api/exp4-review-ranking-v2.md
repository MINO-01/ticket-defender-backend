# exp4 조사 우선순위 조회 API

이 계약은 Data main 03f24bede6bc511c8428a49f79943dd2963cdd28의 docs/api/exp4-review-ranking-v2.md, schemas/exp4_review.py 및 api/routes/multi_event_routes.py에 대응한다.

## 범위와 인증

완료된 full exp3(E1_E2_E3) run의 기존 Data 작업을 조회한다. 신규 작업 생성, 테이블, 점수 계산은 없다. 기존 관리자 JWT, event 접근 역할 및 run 전체 공연의 현재 권한 검사를 매번 재사용한다. exp2와 부분 exp3는 409 EXP4_REQUIRES_FULL_EXP3로 거절한다.

서버는 저장된 data_job_id, tenant_id, supplier_namespace, ledger_version_set_digest, hmac_key_version을 사용한다. 클라이언트는 Data job ID, tenantId, supplierNamespace 및 HMAC key version을 지정하지 않는다. 내부 호출에는 기존 X-TD-Track1-Key 헤더와 URL 허용 정책을 적용한다. 모든 응답은 Cache-Control: no-store다.

## 경로

기본 경로: /api/v1/admin/multi-event-investigations/events/{eventId}/{runId}/exp4/review-units

| 메서드 | 경로 | records |
|---|---|---|
| GET | 기본 경로 | exp4 조사 단위 |
| GET | /{reviewId}/members | {memberId: 불투명 ID} |
| GET | /{reviewId}/sources | 원본 후보 요약 |

세 경로 모두 cursor(생략 가능, 숫자 1~10자리), limit(기본 100, 1~500)을 받는다. 기존 page/pageSize API는 변경하지 않는다. Data의 cursor, nextCursor, totalCount, 순위 및 records 순서를 그대로 유지한다. 응답의 jobId는 검증 후 브라우저용 runId로 바꾼다. 공통 필드는 runId, ledgerVersionSetDigest, scoreVersion, groupingVersion, cursor, nextCursor, totalCount, candidateId, records다. 목록의 candidateId는 null이고 구성원과 출처 응답의 candidateId는 review ID다.

scoreVersion은 exp4-v2-verified-excess-rank, groupingVersion은 exp4-minimal-review-v1이다. review ID는 review-와 64자리 hex, 원본 후보 ID는 기존 multi-와 64자리 hex다.

## 조사 단위

records 항목은 rank, candidateId, score, v1Score, priorityBand, representativeCandidateId, sourceCandidateIds, sourceScores, kind, scoreMeaning, scoreVersion, priorityBandMeaning, scoreBreakdownV2를 담는다. rank는 페이지 안 번호가 아닌 Data의 전체 순위다.

score는 Data의 exp4 점수이며 v1Score는 원본 후보 최대 점수다. Backend에서 점수와 순위를 재계산하지 않는다. priorityBand는 원본 감사 정보이며 priorityBandMeaning=INHERITED_V1_SOURCE_BAND_NOT_V2_BAND다. 기존 HIGH/MEDIUM/LOW 경계를 exp4 점수에 적용하거나 exp4 등급으로 표시하지 않는다.

scoreBreakdownV2는 sourceScore, verifiedExcessAccountFraction, memberCount, accountsWithVerifiedQuantity, accountsWithVerifiedExcess, accountsWithRepeatedVerifiedExcess, verifiedActiveAccountScopePairs, verifiedExcessAccountScopePairs, sourceScopeCount, verifiedScopeCount, quantityEvidenceStatus를 그대로 전달한다.

quantityEvidenceStatus는 UNAVAILABLE, PARTIAL_OBSERVED_LOWER_BOUND, COMPLETE_SOURCE_SCOPE_EVIDENCE 중 하나다. 결측을 초과 없음으로 해석하지 않는다. 점수와 근거는 조사 우선순위 참고값이다.

## 구성원과 원본 근거

Data의 계정 HMAC은 브라우저 응답에 포함하지 않는다. 기존 MEI_MEMBER 해시 방식을 runId와 reviewId 범위에 적용하고 24자리 불투명 memberId로 변환한다. 같은 review 범위에서는 안정적이며 원본 후보 범위의 memberId와 직접 결합하지 않는다.

sources는 Data 원본 후보 요약을 원래 순서대로 전달한다. 계정 HMAC이나 자원 토큰 필드가 없는 기존 CandidateSummary DTO를 사용한다. 구성원 및 관계 근거는 반환된 원본 candidateId로 기존 /candidates/{candidateId}/members 및 /relationships를 조회한다. 조사 단위 전체 구성원에 원본 관계를 임의로 확장하지 않는다.

## 오류

| 상태 | 코드 | 의미 |
|---|---|---|
| 400 | INVALID_MULTI_EVENT_INVESTIGATION_REQUEST | 잘못된 cursor, limit 또는 review ID |
| 404/403 | 기존 권한 오류 | 고객사 또는 전체 공연 범위 접근 불가 |
| 409 | MULTI_EVENT_RESULTS_NOT_AVAILABLE | 원본 run 미완료 |
| 409 | EXP4_REQUIRES_FULL_EXP3 | 전체 exp3가 아님 |
| 409 | EXP4_DATA_JOB_UNAVAILABLE | 원본 Data job 참조 없음 |
| 404 | EXP4_DATA_NOT_FOUND | Data의 원본 작업 또는 조사 단위 없음 |
| 409 | EXP4_DATA_NOT_READY | Data에서 조회 가능 상태가 아님 |
| 422 | EXP4_DATA_REJECTED | Data 정합성 또는 계산 예산 오류 |
| 502 | EXP4_DATA_CONTRACT_INVALID | 응답 작업, digest, 모델, ID 또는 페이지 계약 불일치 |
| 503/502 | EXP4_DATA_UNAVAILABLE | Data 장애 또는 내부 호출 설정 오류 |

Data 오류 본문, 내부 인증정보와 HMAC을 외부 오류에 포함하지 않는다. 오류를 빈 성공 페이지로 바꾸지 않는다. 테스트는 MockRestServiceServer, MockMvc 및 기존 권한 회귀를 사용하며 실제 서버, 브라우저, 제품 E2E와 독립 평가를 실행하지 않는다.
