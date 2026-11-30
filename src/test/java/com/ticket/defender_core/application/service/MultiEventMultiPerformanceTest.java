package com.ticket.defender_core.application.service;

import com.ticket.defender_core.adapter.out.api.FastApiAdapter;
import com.ticket.defender_core.adapter.out.api.FastApiResponseContractException;
import com.ticket.defender_core.adapter.out.api.dto.MultiEventAnalysisDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 같은 공연의 서로 다른 회차를 반복 근거로 쓰는 다회차 실행과 Data 계약 재검증. */
class MultiEventMultiPerformanceTest {
    private static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-000000000010");
    private static final UUID MEMBERSHIP = UUID.fromString("00000000-0000-4000-8000-000000000020");
    private static final UUID EVENT = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID PERFORMANCE_A = UUID.fromString("00000000-0000-4000-8000-000000000041");
    private static final UUID PERFORMANCE_B = UUID.fromString("00000000-0000-4000-8000-000000000042");
    private static final UUID VERSION_A = UUID.fromString("00000000-0000-4000-8000-000000000051");
    private static final UUID VERSION_B = UUID.fromString("00000000-0000-4000-8000-000000000052");

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private CandidatePipelineAccess access;
    private MultiEventInvestigationService service;
    private final List<String> updates = new ArrayList<>();
    private final List<Object[]> updateArguments = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        tx = mock(TransactionTemplate.class);
        access = mock(CandidatePipelineAccess.class);
        service = new MultiEventInvestigationService(jdbc, tx, access, mock(FastApiAdapter.class), true, "supplier-a");
        when(access.event(EVENT, MultiEventInvestigationService.ROLES)).thenReturn(new CandidatePipelineAccess.Scope(TENANT, EVENT, MEMBERSHIP, null));
        when(tx.execute(any())).thenAnswer(invocation -> ((TransactionCallback<?>) invocation.getArgument(0)).doInTransaction(null));
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(invocation -> {
            updates.add(invocation.getArgument(0));
            Object[] all = invocation.getArguments();
            updateArguments.add(java.util.Arrays.copyOfRange(all, 1, all.length));
            return 1;
        });
    }

    @Test
    void oneEventWithTwoPerformancesCreatesARunWithTheMultiPerformanceScoreVersion() {
        stubCreate(List.of(scope(PERFORMANCE_A, VERSION_A, "supplier-a"), scope(PERFORMANCE_B, VERSION_B, "supplier-a")), "key-v1", "key-v1");

        var accepted = service.create("idempotency-1", request());

        assertThat(accepted.status()).isEqualTo("PENDING");
        assertThat(updates.getFirst()).contains("score_version").doesNotContain("multi-event-recurrence");
        assertThat(updateArguments.getFirst())
                .contains(MultiEventInvestigationService.SCORE_VERSION);
        assertThat(updates.stream().filter(sql -> sql.contains("td_multi_event_investigation_scopes"))).hasSize(2);
    }

    private MultiEventInvestigationService exp3Service(boolean evaluationOptions) {
        var exp3 = new MultiEventInvestigationService(jdbc, tx, access, mock(FastApiAdapter.class), null, true, "supplier-a", true, true, true);
        exp3.enableEvaluationOptionsForTest(evaluationOptions);
        return exp3;
    }

    private static MultiEventInvestigationService.CreateRequest evaluationRequest(String scoreVersion, String stage, OffsetDateTime asOf) {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5);
        return new MultiEventInvestigationService.CreateRequest(List.of(EVENT), null, end.minusDays(1), end, scoreVersion, stage, asOf);
    }

    @Test
    void evaluationStageAndAsOfAreRejectedOutsideTheIsolatedEvaluationSetting() {
        stubCreate(List.of(scope(PERFORMANCE_A, VERSION_A, "supplier-a"), scope(PERFORMANCE_B, VERSION_B, "supplier-a")), "key-v1", "key-v1");

        assertThatThrownBy(() -> exp3Service(false).create("eval-1",
                evaluationRequest(MultiEventInvestigationService.EXP3_SCORE_VERSION, "E1", null)))
                .isInstanceOf(CaseApiException.class).extracting("code").isEqualTo("EVALUATION_OPTIONS_DISABLED");
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5);
        assertThatThrownBy(() -> exp3Service(false).create("eval-2", new MultiEventInvestigationService.CreateRequest(
                List.of(EVENT), null, end.minusDays(1), end, null, null, end)))
                .isInstanceOf(CaseApiException.class).extracting("code").isEqualTo("EVALUATION_OPTIONS_DISABLED");
        assertThat(updates).isEmpty();
    }

    @Test
    void evaluationStageRecordsItsRegisteredProjectionAndTheSetAsOf() {
        stubCreate(List.of(scope(PERFORMANCE_A, VERSION_A, "supplier-a"), scope(PERFORMANCE_B, VERSION_B, "supplier-a")), "key-v1", "key-v1");
        var request = evaluationRequest(MultiEventInvestigationService.EXP3_SCORE_VERSION, "E1", null);
        var withAsOf = new MultiEventInvestigationService.CreateRequest(request.eventIds(), null, request.analysisStartAt(),
                request.analysisEndAt(), request.scoreVersion(), "E1", request.analysisEndAt());

        exp3Service(true).create("eval-3", withAsOf);

        assertThat(updates.getFirst()).contains("feature_stage");
        Object[] arguments = updateArguments.getFirst();
        assertThat(arguments).contains(MultiEventInvestigationService.EXP3_E1_PROJECTION_VERSION, "E1",
                java.sql.Timestamp.from(request.analysisEndAt().toInstant()));
    }

    @Test
    void evaluationOptionsRejectWrongStageOrAsOfOutsideTheAllowedRange() {
        stubCreate(List.of(scope(PERFORMANCE_A, VERSION_A, "supplier-a"), scope(PERFORMANCE_B, VERSION_B, "supplier-a")), "key-v1", "key-v1");
        var service = exp3Service(true);
        var base = evaluationRequest(MultiEventInvestigationService.SCORE_VERSION, null, null);
        // exp2에는 exp3 기능 단계를 줄 수 없습니다.
        assertThatThrownBy(() -> service.create("eval-4", new MultiEventInvestigationService.CreateRequest(base.eventIds(), null,
                base.analysisStartAt(), base.analysisEndAt(), base.scoreVersion(), "E1", null)))
                .isInstanceOf(CaseApiException.class).extracting("code").isEqualTo("INVALID_MULTI_EVENT_INVESTIGATION_REQUEST");
        // 알 수 없는 단계, 분석 종료 전 기준 시각, 미래 기준 시각은 거절합니다.
        for (var bad : List.of(
                new MultiEventInvestigationService.CreateRequest(base.eventIds(), null, base.analysisStartAt(), base.analysisEndAt(),
                        MultiEventInvestigationService.EXP3_SCORE_VERSION, "E3_ONLY", null),
                new MultiEventInvestigationService.CreateRequest(base.eventIds(), null, base.analysisStartAt(), base.analysisEndAt(),
                        base.scoreVersion(), null, base.analysisEndAt().minusSeconds(1)),
                new MultiEventInvestigationService.CreateRequest(base.eventIds(), null, base.analysisStartAt(), base.analysisEndAt(),
                        base.scoreVersion(), null, OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(10)))) {
            assertThatThrownBy(() -> service.create("eval-bad", bad))
                    .isInstanceOf(CaseApiException.class).extracting("code").isEqualTo("INVALID_MULTI_EVENT_INVESTIGATION_REQUEST");
        }
        assertThat(updates).isEmpty();
    }

    @Test
    void e1StageRejectsResourceContinuityAndProjectionFromAnotherStage() {
        String exp3 = MultiEventInvestigationService.EXP3_SCORE_VERSION;
        var score = new MultiEventAnalysisDto.ScoreBreakdown(.30,.68,.25,.50,0.0,.051,"NEUTRAL_NO_POLICY","UNKNOWN");
        var reason = new MultiEventAnalysisDto.EvidenceReason("REBOOK_CHAIN",2,List.of(PERFORMANCE_A.toString()),1);
        var scopes = Map.of("event-1|"+PERFORMANCE_A+"|"+VERSION_A+"|batch-a", scopeA());
        var e1Candidate = new MultiEventAnalysisDto.CandidateSummary("multi-"+"d".repeat(64),"LOW",exp3,
                MultiEventInvestigationService.EXP3_E1_PROJECTION_VERSION,2,1,1,0,List.of(scopeA()),List.of("REBOOK_CHAIN"),
                List.of(),List.of(),List.of(),score,"multi-"+"d".repeat(64),null,0,score.score(),List.of(reason),null,List.of(scopeA()),List.of());

        assertThatCode(() -> service.validateCandidateSummary(e1Candidate, scopes, exp3,
                MultiEventInvestigationService.EXP3_E1_PROJECTION_VERSION)).doesNotThrowAnyException();
        // 다른 단계 projection의 결과는 거절합니다.
        assertThatThrownBy(() -> service.validateCandidateSummary(e1Candidate, scopes, exp3,
                MultiEventInvestigationService.EXP3_PROJECTION_VERSION)).isInstanceOf(FastApiResponseContractException.class);
        // E1 단계에 E2 신호가 오면 거절합니다.
        var withE2 = new MultiEventAnalysisDto.CandidateSummary(e1Candidate.candidateId(),"LOW",exp3,
                MultiEventInvestigationService.EXP3_E1_PROJECTION_VERSION,2,1,1,0,List.of(scopeA()),List.of("REBOOK_CHAIN","RESOURCE_CONTINUITY"),
                List.of(),List.of(),List.of(),score,e1Candidate.familyId(),null,0,score.score(),List.of(reason),null,List.of(scopeA()),List.of());
        assertThatThrownBy(() -> service.validateCandidateSummary(withE2, scopes, exp3,
                MultiEventInvestigationService.EXP3_E1_PROJECTION_VERSION)).isInstanceOf(FastApiResponseContractException.class);
        assertThat(MultiEventInvestigationService.exp3StageOf(MultiEventInvestigationService.EXP3_E1_E2_PROJECTION_VERSION)).isEqualTo("E1_E2");
        assertThat(MultiEventInvestigationService.exp3StageOf(MultiEventInvestigationService.EXP3_PROJECTION_VERSION)).isEqualTo("E1_E2_E3");
    }

    @Test
    void oneEventWithOnePerformanceIsRejected() {
        stubCreate(List.of(scope(PERFORMANCE_A, VERSION_A, "supplier-a")), "key-v1");

        assertThatThrownBy(() -> service.create("idempotency-2", request()))
                .isInstanceOf(CaseApiException.class).extracting("code").isEqualTo("MULTI_EVENT_PERFORMANCE_SCOPE_REQUIRED");
        assertThat(updates).isEmpty();
    }

    @Test
    void mixedSupplierNamespacesAreNeverCombined() {
        stubCreate(List.of(scope(PERFORMANCE_A, VERSION_A, "supplier-a"), scope(PERFORMANCE_B, VERSION_B, "supplier-b")), "key-v1", "key-v1");

        assertThatThrownBy(() -> service.create("idempotency-3", request()))
                .isInstanceOf(CaseApiException.class).extracting("code").isEqualTo("MULTI_EVENT_SUPPLIER_MIXED");
        assertThat(updates).isEmpty();
    }

    @Test
    void mixedHmacKeyVersionsAreNeverCombined() {
        stubCreate(List.of(scope(PERFORMANCE_A, VERSION_A, "supplier-a"), scope(PERFORMANCE_B, VERSION_B, "supplier-a")), "key-v1", "key-v2");

        assertThatThrownBy(() -> service.create("idempotency-4", request()))
                .isInstanceOf(CaseApiException.class).extracting("code").isEqualTo("MULTI_EVENT_IDENTITY_CONTRACT_UNAVAILABLE");
        assertThat(updates).isEmpty();
    }

    @Test
    void candidateSummaryAcceptsOneEventTwoPerformancesWithPaymentAndIpWindowScoreSignals() {
        var candidate = candidate(1, 2, List.of("ip_window:CORPORATE_EDU", "payment_hash"), List.of("address_hash", "device_id_hash", "phone_hash", "refund_account_hash"),
                recurrenceFor(2));
        assertThatCode(() -> service.validateCandidateSummary(candidate, fixedScopes())).doesNotThrowAnyException();
    }

    @Test
    void exp3CandidateAcceptsSinglePerformanceRebookingEvidenceWithoutLegacyRelationshipRows() {
        var score = new MultiEventAnalysisDto.ScoreBreakdown(.30,.68,.25,.50,0.0,.051,"NEUTRAL_NO_POLICY","UNKNOWN");
        var reason = new MultiEventAnalysisDto.EvidenceReason("REBOOK_CHAIN",2,List.of(PERFORMANCE_A.toString()),1);
        var candidate = new MultiEventAnalysisDto.CandidateSummary("multi-"+"d".repeat(64),"LOW",
                MultiEventInvestigationService.EXP3_SCORE_VERSION,MultiEventInvestigationService.EXP3_PROJECTION_VERSION,
                2,1,1,0,List.of(scopeA()),List.of("REBOOK_CHAIN"),List.of(),List.of(),List.of(),score,
                "multi-"+"d".repeat(64),null,0,score.score(),List.of(reason),null,List.of(),List.of());
        var scopes=Map.of("event-1|"+PERFORMANCE_A+"|"+VERSION_A+"|batch-a",scopeA());

        assertThatCode(() -> service.validateCandidateSummary(candidate,scopes,MultiEventInvestigationService.EXP3_SCORE_VERSION))
                .doesNotThrowAnyException();
        assertThat(MultiEventInvestigationService.relationshipSignalsConsistent(Set.of(),candidate)).isTrue();
    }

    private static MultiEventAnalysisDto.CandidateSummary e2Candidate(double q,double r,List<String> signals,
            List<MultiEventAnalysisDto.ResourceContinuityLink> links,Double e2Q) {
        double b=.5*q+.5*r, score=Math.round(.8*.68*b*10_000.0)/10_000.0;
        var breakdown=new MultiEventAnalysisDto.ScoreBreakdown(.8,.68,b,q,r,score,"VERIFIED","POLICY_SNAPSHOT_AND_QUANTITY_VERIFIED");
        String band=score>=.40?"HIGH":score>=.20?"MEDIUM":"LOW";
        return new MultiEventAnalysisDto.CandidateSummary("multi-"+"b".repeat(64),band,
                MultiEventInvestigationService.EXP3_SCORE_VERSION,MultiEventInvestigationService.EXP3_PROJECTION_VERSION,
                2,1,1,1,List.of(scopeA()),signals,List.of(),List.of(),List.of(),breakdown,
                "multi-"+"b".repeat(64),null,0,score,List.of(),e2Q,links.isEmpty()?List.of():List.of(scopeA()),links);
    }

    private static MultiEventAnalysisDto.ResourceContinuityLink e2Link(List<String> types,boolean self,boolean neighbor,String basis) {
        return new MultiEventAnalysisDto.ResourceContinuityLink("multi-"+"a".repeat(64),types,self,neighbor,basis,List.of(scopeB()));
    }

    @Test
    void exp3E2AcceptsLowQEndpointThatSharesTwoResourceTypesWithItsNeighbor() {
        // 이전 run 차단 사례: 자기 근거 자원 1종, Q<0.95지만 이웃 후보와 2종을 공유하므로 사전등록상 유효합니다.
        var link=e2Link(List.of("device_id_hash","refund_account_hash"),true,true,"MULTI_TYPE_SHARED");
        var candidate=e2Candidate(1/3.0,1/3.0,List.of("RESOURCE_CONTINUITY","device_id_hash"),List.of(link),1/3.0);

        assertThatCode(() -> service.validateCandidateSummary(candidate,fixedScopes(),MultiEventInvestigationService.EXP3_SCORE_VERSION))
                .doesNotThrowAnyException();
        assertThat(service.validateResourceContinuityLinks(candidate,fixedScopes(),true)).isEqualTo(1/3.0);
    }

    @Test
    void exp3E2SingleTypeNeighborOnlyEndpointKeepsItsOwnRecurrence() {
        var incoming=e2Link(List.of("device_id_hash"),false,true,"NOT_QUALIFIED");
        var candidate=e2Candidate(.5,0.0,List.of("RESOURCE_CONTINUITY","device_id_hash"),List.of(incoming),.5);

        assertThatCode(() -> service.validateCandidateSummary(candidate,fixedScopes(),MultiEventInvestigationService.EXP3_SCORE_VERSION))
                .doesNotThrowAnyException();
    }

    @Test
    void exp3CandidateWithoutLinksUsesActiveScopesOutsideItsEvidenceScopesForR3() {
        // S11: 근거 회차가 A 하나여도 구성원이 B에서도 ACTIVE 티켓을 보유하면 P0={A,B}, R3=1/3입니다.
        var score=new MultiEventAnalysisDto.ScoreBreakdown(.3,.68,.4167,.5,1/3.0,Math.round(.3*.68*(.5*.5+.5/3.0)*10_000.0)/10_000.0,"NEUTRAL_NO_POLICY","UNKNOWN");
        var reason=new MultiEventAnalysisDto.EvidenceReason("REBOOK_CHAIN",2,List.of(PERFORMANCE_A.toString()),1);
        var breakdown=new MultiEventAnalysisDto.ScoreBreakdown(score.L(),score.G(),.5*score.Q()+.5*score.R(),score.Q(),score.R(),
                Math.round(score.L()*score.G()*(.5*score.Q()+.5*score.R())*10_000.0)/10_000.0,"NEUTRAL_NO_POLICY","UNKNOWN");
        var candidate=new MultiEventAnalysisDto.CandidateSummary("multi-"+"d".repeat(64),"LOW",
                MultiEventInvestigationService.EXP3_SCORE_VERSION,MultiEventInvestigationService.EXP3_PROJECTION_VERSION,
                2,1,1,0,List.of(scopeA()),List.of("REBOOK_CHAIN"),List.of(),List.of(),List.of(),breakdown,
                "multi-"+"d".repeat(64),null,0,breakdown.score(),List.of(reason),null,List.of(scopeA(),scopeB()),List.of());
        String exp3=MultiEventInvestigationService.EXP3_SCORE_VERSION;

        assertThatCode(() -> service.validateCandidateSummary(candidate,fixedScopes(),exp3)).doesNotThrowAnyException();
        assertThat(service.validateResourceContinuityLinks(candidate,fixedScopes(),true)).isEqualTo(1/3.0);
        // 근거 회차 수(1)로 계산한 이전 R=0은 사전등록 P0와 맞지 않아 거절합니다.
        var oldRecurrence=new MultiEventAnalysisDto.ScoreBreakdown(.3,.68,.25,.5,0.0,Math.round(.3*.68*.25*10_000.0)/10_000.0,"NEUTRAL_NO_POLICY","UNKNOWN");
        var stale=new MultiEventAnalysisDto.CandidateSummary(candidate.candidateId(),"LOW",exp3,MultiEventInvestigationService.EXP3_PROJECTION_VERSION,
                2,1,1,0,List.of(scopeA()),List.of("REBOOK_CHAIN"),List.of(),List.of(),List.of(),oldRecurrence,
                candidate.familyId(),null,0,oldRecurrence.score(),List.of(reason),null,List.of(scopeA(),scopeB()),List.of());
        assertThatThrownBy(() -> service.validateCandidateSummary(stale,fixedScopes(),exp3)).isInstanceOf(FastApiResponseContractException.class);
        // exp3 후보는 P0 목록을 반드시 보내야 하고, exp2 후보는 보낼 수 없습니다.
        var missingP0=new MultiEventAnalysisDto.CandidateSummary(candidate.candidateId(),"LOW",exp3,MultiEventInvestigationService.EXP3_PROJECTION_VERSION,
                2,1,1,0,List.of(scopeA()),List.of("REBOOK_CHAIN"),List.of(),List.of(),List.of(),breakdown,
                candidate.familyId(),null,0,breakdown.score(),List.of(reason),null,null,List.of());
        assertThatThrownBy(() -> service.validateResourceContinuityLinks(missingP0,fixedScopes(),true)).isInstanceOf(FastApiResponseContractException.class);
        assertThatThrownBy(() -> service.validateResourceContinuityLinks(candidate,fixedScopes(),false)).isInstanceOf(FastApiResponseContractException.class);
    }

    @Test
    void scoreRoundingAcceptsDataHalfEvenTieButRejectsOtherDifferences() {
        // 실제 개발 리허설 사례: 원시값 0.10625는 Data round(짝수 쪽) 0.1062, 위쪽 반올림 0.1063입니다.
        assertThat(MultiEventInvestigationService.roundedScoreConsistent(0.1062,0.10625)).isTrue();
        assertThat(MultiEventInvestigationService.roundedScoreConsistent(0.1063,0.10625)).isTrue();
        assertThat(MultiEventInvestigationService.roundedScoreConsistent(0.1061,0.10625)).isFalse();
        assertThat(MultiEventInvestigationService.roundedScoreConsistent(0.10625,0.10625)).isFalse();
        assertThat(MultiEventInvestigationService.roundedScoreConsistent(0.2544,0.25440001)).isTrue();
    }

    @Test
    void e2SharedResourceMustConnectObservationsFromDifferentEvents() {
        // 사전등록 E2: 같은 자원 값이 서로 다른 event 관측으로 이어질 때만 공유로 인정합니다.
        assertThat(MultiEventInvestigationService.sharedAcrossEvents(
                Map.of("token-1",Set.of("event-a")),Map.of("token-1",Set.of("event-b")))).isTrue();
        assertThat(MultiEventInvestigationService.sharedAcrossEvents(
                Map.of("token-1",Set.of("event-a")),Map.of("token-1",Set.of("event-a")))).isFalse();
        assertThat(MultiEventInvestigationService.sharedAcrossEvents(
                Map.of("token-1",Set.of("event-a")),Map.of("token-2",Set.of("event-b")))).isFalse();
        assertThat(MultiEventInvestigationService.recurrenceFromScopes(List.of(),List.of(scopeB()))).isZero();
    }

    @Test
    void exp3E2RejectsLinksThatDoNotFollowThePreregisteredEndpointRules() {
        String exp3=MultiEventInvestigationService.EXP3_SCORE_VERSION;
        var signals=List.of("RESOURCE_CONTINUITY","device_id_hash");
        // 한 유형 공유인데 Q<0.95 endpoint가 자격을 주장합니다.
        var lowQSingle=e2Candidate(.5,1/3.0,signals,List.of(e2Link(List.of("device_id_hash"),true,false,"SINGLE_TYPE_VERIFIED_Q")),.5);
        assertThatThrownBy(() -> service.validateCandidateSummary(lowQSingle,fixedScopes(),exp3)).isInstanceOf(FastApiResponseContractException.class);
        // 링크 없는 RESOURCE_CONTINUITY는 계약 오류입니다.
        var noLink=e2Candidate(.5,0.0,signals,List.of(),null);
        assertThatThrownBy(() -> service.validateCandidateSummary(noLink,fixedScopes(),exp3)).isInstanceOf(FastApiResponseContractException.class);
        // R이 P0와 이웃 P0 합집합(회차 2개, 1/3)과 다릅니다.
        var badRecurrence=e2Candidate(1/3.0,1.0,signals,List.of(e2Link(List.of("device_id_hash","refund_account_hash"),true,true,"MULTI_TYPE_SHARED")),1/3.0);
        assertThatThrownBy(() -> service.validateCandidateSummary(badRecurrence,fixedScopes(),exp3)).isInstanceOf(FastApiResponseContractException.class);
        // 보유기간 계약이 없는 연락처 유형은 재검증할 수 없어 거절합니다.
        var phone=e2Candidate(1.0,1/3.0,signals,List.of(e2Link(List.of("phone_hash"),true,false,"SINGLE_TYPE_VERIFIED_Q")),1.0);
        assertThatThrownBy(() -> service.validateCandidateSummary(phone,fixedScopes(),exp3)).isInstanceOf(FastApiResponseContractException.class);
        // 두 유형 공유인데 한쪽만 통과했다고 보냅니다.
        var halfMulti=e2Candidate(1/3.0,1/3.0,signals,List.of(e2Link(List.of("device_id_hash","refund_account_hash"),true,false,"MULTI_TYPE_SHARED")),1/3.0);
        assertThatThrownBy(() -> service.validateCandidateSummary(halfMulti,fixedScopes(),exp3)).isInstanceOf(FastApiResponseContractException.class);
        // exp2 결과에는 E2 링크가 올 수 없습니다.
        assertThatThrownBy(() -> service.validateResourceContinuityLinks(badRecurrence,fixedScopes(),false)).isInstanceOf(FastApiResponseContractException.class);
    }

    @Test
    void exp3MemberEvidenceAllowsHighQuantityWithoutPeerRelationships() {
        var candidateReason = new MultiEventAnalysisDto.EvidenceReason("HIGH_QUANTITY",1,
                List.of(PERFORMANCE_A.toString(),PERFORMANCE_B.toString()),1);
        var memberReason = new MultiEventAnalysisDto.MemberEvidenceReason("HIGH_QUANTITY",0,
                List.of(PERFORMANCE_A.toString(),PERFORMANCE_B.toString()));

        assertThatCode(() -> service.validateMemberEvidence(List.of(memberReason),List.of(candidateReason),2,List.of(scopeA(),scopeB())))
                .doesNotThrowAnyException();
    }

    @Test
    void exp3ModelOptionFailsClosedUntilAllInputFlagsAreEnabled() {
        var options=service.availableModels(EVENT);

        assertThat(options).hasSize(2);
        assertThat(options.get(0).enabled()).isTrue();
        assertThat(options.get(1).scoreVersion()).isEqualTo(MultiEventInvestigationService.EXP3_SCORE_VERSION);
        assertThat(options.get(1).enabled()).isFalse();
    }

    @Test
    void candidateSummaryRejectsRecurrenceComputedFromEventCountAndUnknownSignals() {
        // 회차 2개, event 1개에서 event 수로 계산한 R(0)은 사전 등록 정의와 다릅니다.
        var eventBased = candidate(1, 2, List.of("device_id_hash"), List.of(), 0.0);
        assertThatThrownBy(() -> service.validateCandidateSummary(eventBased, fixedScopes())).isInstanceOf(FastApiResponseContractException.class);

        var unknown = candidate(1, 2, List.of("raw_ip"), List.of(), recurrenceFor(2));
        assertThatThrownBy(() -> service.validateCandidateSummary(unknown, fixedScopes())).isInstanceOf(FastApiResponseContractException.class);

        var badUnavailable = candidate(1, 2, List.of("device_id_hash"), List.of("ip_window:UNKNOWN"), recurrenceFor(2));
        assertThatThrownBy(() -> service.validateCandidateSummary(badUnavailable, fixedScopes())).isInstanceOf(FastApiResponseContractException.class);

        var retired = new MultiEventAnalysisDto.CandidateSummary("multi-" + "c".repeat(64), "LOW", MultiEventInvestigationService.RETIRED_SCORE_VERSION,
                "projection-v2.2-exp2-ipwindow-softhub", 2, 1, 2, 1, List.of(scopeA(), scopeB()), List.of("device_id_hash"), List.of(), List.of(), List.of(),
                breakdown(recurrenceFor(2)),"multi-"+"c".repeat(64),null,0,breakdown(recurrenceFor(2)).score(),List.of(),null,List.of(),List.of());
        assertThatThrownBy(() -> service.validateCandidateSummary(retired, fixedScopes())).isInstanceOf(FastApiResponseContractException.class);
    }

    @Test
    void candidateReasonsMustMatchSupportedSignalsAndFixedPerformances() {
        var deviceReason = new MultiEventAnalysisDto.EvidenceReason("SHARED_DEVICE",2,
                List.of(PERFORMANCE_A.toString(),PERFORMANCE_B.toString()),1);
        assertThatCode(() -> service.validateReasonSummary(List.of(deviceReason),2,2,List.of(scopeA(),scopeB()),List.of("device_id_hash")))
                .doesNotThrowAnyException();

        var refundReason = new MultiEventAnalysisDto.EvidenceReason("SHARED_REFUND_ACCOUNT",2,
                List.of(PERFORMANCE_A.toString(),PERFORMANCE_B.toString()),1);
        assertThatThrownBy(() -> service.validateReasonSummary(List.of(refundReason),2,2,List.of(scopeA(),scopeB()),List.of("device_id_hash")))
                .isInstanceOf(FastApiResponseContractException.class);
    }

    @Test
    void memberReasonPeerCountAndPerformanceListMustFitCandidateEvidence() {
        var candidateReason = new MultiEventAnalysisDto.EvidenceReason("SHARED_DEVICE",2,
                List.of(PERFORMANCE_A.toString(),PERFORMANCE_B.toString()),1);
        var memberReason = new MultiEventAnalysisDto.MemberEvidenceReason("SHARED_DEVICE",1,List.of(PERFORMANCE_A.toString()));
        assertThatCode(() -> service.validateMemberEvidence(List.of(memberReason),List.of(candidateReason),2,List.of(scopeA(),scopeB())))
                .doesNotThrowAnyException();

        var invalidPeer = new MultiEventAnalysisDto.MemberEvidenceReason("SHARED_DEVICE",2,List.of(PERFORMANCE_A.toString()));
        assertThatThrownBy(() -> service.validateMemberEvidence(List.of(invalidPeer),List.of(candidateReason),2,List.of(scopeA(),scopeB())))
                .isInstanceOf(FastApiResponseContractException.class);
    }

    @Test
    void coclusterRelationshipMustSpanTwoPerformancesAndStrongRelationsMustBeScoreSignals() {
        var candidate = candidate(1, 2, List.of("ip_window:RESIDENTIAL"), List.of(), recurrenceFor(2));
        var cocluster = new MultiEventAnalysisDto.RelationshipSummary("rel-1", "stable_account_cocluster", 2, 2, List.of(scopeA(), scopeB()));
        assertThatCode(() -> service.validateRelationshipSummary(candidate, cocluster, fixedScopes())).doesNotThrowAnyException();

        var onePerformance = new MultiEventAnalysisDto.RelationshipSummary("rel-2", "stable_account_cocluster", 2, 1, List.of(scopeA()));
        assertThatThrownBy(() -> service.validateRelationshipSummary(candidate, onePerformance, fixedScopes()))
                .isInstanceOf(FastApiResponseContractException.class);

        var unknownType = new MultiEventAnalysisDto.RelationshipSummary("rel-3", "payment_hash", 2, 2, List.of(scopeA(), scopeB()));
        assertThatThrownBy(() -> service.validateRelationshipSummary(candidate, unknownType, fixedScopes()))
                .isInstanceOf(FastApiResponseContractException.class);

        assertThat(MultiEventInvestigationService.relationshipSignalsConsistent(Set.of("stable_account_cocluster"), candidate)).isTrue();
        assertThat(MultiEventInvestigationService.relationshipSignalsConsistent(Set.of("device_id_hash"), candidate)).isFalse();
        assertThat(MultiEventInvestigationService.relationshipSignalsConsistent(Set.of(), candidate)).isFalse();
        var device = candidate(1, 2, List.of("device_id_hash", "payment_hash"), List.of(), recurrenceFor(2));
        assertThat(MultiEventInvestigationService.relationshipSignalsConsistent(Set.of("device_id_hash", "stable_account_cocluster"), device)).isTrue();
    }

    @Test
    void retiredScoreVersionRunsAreReadOnlyAndCannotBeRetried() {
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains("from td_multi_event_investigation_runs r")) return List.of(run());
            if (sql.contains("select distinct event_id")) return List.of(EVENT);
            return List.of();
        }).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));
        when(jdbc.queryForObject(contains("select score_version"), eq(String.class), any(Object[].class)))
                .thenReturn(MultiEventInvestigationService.RETIRED_SCORE_VERSION);

        assertThatThrownBy(() -> service.retry(EVENT, UUID.fromString("00000000-0000-4000-8000-000000000030")))
                .isInstanceOf(CaseApiException.class).extracting("code").isEqualTo("SCORE_VERSION_RETIRED");
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    /** Data의 int(purchased_at.timestamp()) // 600 으로 계산한 경계 시각 고정 벡터입니다. */
    @ParameterizedTest
    @CsvSource({
            "2026-01-01T00:09:59.999999,2945376",
            "2026-01-01T00:10:00,2945377",
            "2026-01-01T00:19:59,2945377",
            "2026-01-01T00:20:00,2945378",
            "1970-01-01T00:09:59,0",
            "2026-11-25T23:59:59.500000,2992751"
    })
    void ipWindowBucketMatchesTheDataTokenBoundary(String utc, long expected) {
        assertThat(MultiEventInvestigationService.ipWindowBucket(LocalDateTime.parse(utc))).isEqualTo(expected);
        assertThat(MultiEventInvestigationService.IP_WINDOW_BUCKET_SQL.formatted("r.purchased_at"))
                .isEqualTo("(timestampdiff(second,'1970-01-01 00:00:00',r.purchased_at) div 600)");
    }

    private void stubCreate(List<MultiEventInvestigationService.Scope> heads, String... keyVersions) {
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            RowMapper<?> mapper = invocation.getArgument(1);
            if (sql.contains("from td_bulk_ledger_publication_heads h")) return heads;
            if (sql.contains("group by version_id,hmac_purpose,hmac_key_version")) {
                List<Object> rows = new ArrayList<>();
                for (int index = 0; index < keyVersions.length && index < heads.size(); index++) {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString(1)).thenReturn(heads.get(index).versionId().toString());
                    when(rs.getString(2)).thenReturn("TRACK1_CONNECTION");
                    when(rs.getString(3)).thenReturn(keyVersions[index]);
                    rows.add(mapper.mapRow(rs, index));
                }
                return rows;
            }
            return List.of();
        }).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));
    }

    private static MultiEventInvestigationService.CreateRequest request() {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1);
        return new MultiEventInvestigationService.CreateRequest(List.of(EVENT), null, end.minusDays(1), end);
    }

    private static MultiEventInvestigationService.Scope scope(UUID performance, UUID version, String supplier) {
        return new MultiEventInvestigationService.Scope(EVENT, performance, version, "event-1", "batch-" + performance, supplier, null);
    }

    private static double recurrenceFor(int performances) { return Math.min((performances - 1) / 3.0, 1.0); }

    private static MultiEventAnalysisDto.ScoreBreakdown breakdown(double recurrence) {
        double q = 0.5, l = 0.5, g = 0.68, b = 0.5 * q + 0.5 * recurrence;
        return new MultiEventAnalysisDto.ScoreBreakdown(l, g, b, q, recurrence, Math.round(l * g * b * 10_000.0) / 10_000.0, "NEUTRAL_NO_POLICY", "UNKNOWN");
    }

    private static MultiEventAnalysisDto.CandidateSummary candidate(int events, int performances, List<String> available, List<String> unavailable, double recurrence) {
        var score = breakdown(recurrence);
        String band = score.score() >= .40 ? "HIGH" : score.score() >= .20 ? "MEDIUM" : "LOW";
        return new MultiEventAnalysisDto.CandidateSummary("multi-" + "c".repeat(64), band, MultiEventInvestigationService.SCORE_VERSION,
                "projection-v2.2-exp2-ipwindow-softhub", 2, events, performances, 2, List.of(scopeA(), scopeB()), available, List.of(), unavailable,
                List.of("NORMAL_SHARED_POSSIBLE"), score,"multi-"+"c".repeat(64),null,0,score.score(),List.of(),null,List.of(),List.of());
    }

    private static MultiEventAnalysisDto.LedgerScope scopeA() { return new MultiEventAnalysisDto.LedgerScope("event-1", PERFORMANCE_A, VERSION_A, "batch-a"); }
    private static MultiEventAnalysisDto.LedgerScope scopeB() { return new MultiEventAnalysisDto.LedgerScope("event-1", PERFORMANCE_B, VERSION_B, "batch-b"); }

    private static Map<String, MultiEventAnalysisDto.LedgerScope> fixedScopes() {
        return Map.of("event-1|" + PERFORMANCE_A + "|" + VERSION_A + "|batch-a", scopeA(),
                "event-1|" + PERFORMANCE_B + "|" + VERSION_B + "|batch-b", scopeB());
    }

    private static String contains(String value) { return org.mockito.ArgumentMatchers.contains(value); }

    private static MultiEventInvestigationService.Run run() {
        OffsetDateTime now = OffsetDateTime.parse("2026-11-25T00:00:00Z");
        return new MultiEventInvestigationService.Run(UUID.fromString("00000000-0000-4000-8000-000000000030"), "RETRYABLE", "DATA_UNAVAILABLE",
                "d".repeat(64), MultiEventInvestigationService.RETIRED_SCORE_VERSION, "projection-v2.2-exp2-ipwindow-softhub", null,
                now, now.minusDays(2), now.minusDays(1), now.minusDays(1), now, null);
    }
}
