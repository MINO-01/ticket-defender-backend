package com.ticket.defender_core.application.service;

import com.ticket.defender_core.security.AdminRole;
import com.ticket.defender_core.adapter.out.api.FastApiAdapter;
import com.ticket.defender_core.adapter.out.api.FastApiResponseContractException;
import com.ticket.defender_core.adapter.out.api.dto.MultiEventAnalysisDto;
import com.ticket.defender_core.adapter.out.api.dto.Exp4ReviewDto;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Spring 소유의 다공연 실행 범위와 조회 모델입니다. 원장 head는 생성 시점에 고정한다. */
@Service
public class MultiEventInvestigationService {
    private static final Logger log=LoggerFactory.getLogger(MultiEventInvestigationService.class);
    static final Set<AdminRole> ROLES=Set.of(AdminRole.TENANT_ADMIN,AdminRole.ANALYST,AdminRole.REVIEWER,AdminRole.APPROVER);
    private static final int MAX_JSON_TICKETS=50_000;
    private static final int MAX_ARTIFACT_TICKETS=400_000;
    private static final int MAX_EXP3_QUANTITY_RECORDS=1_200_500;
    private static final long DEFAULT_MAX_ARTIFACT_BYTES=1_073_741_824L;
    private static final long MAX_IMPORTED_MEMBER_ROWS=5_000_000L;
    private static final long MAX_IMPORTED_RELATIONSHIP_MEMBER_ROWS=5_000_000L;
    private static final int MYSQL_STREAMING_FETCH_SIZE=Integer.MIN_VALUE;
    private static final int RESULT_PAGE_SIZE=100;
    private static final int MEMBER_PAGE_SIZE=500;
    private static final String FULL_SCOPE_AUTHORIZATION = """
        not exists (
          select 1 from td_multi_event_investigation_scopes related
          left join events related_event on related_event.id=related.event_id and related_event.tenant_id=related.tenant_id
          where related.run_id=r.id and (
            related.tenant_id<>r.tenant_id or related_event.id is null or not exists (
              select 1 from membership_events current_grant
              where current_grant.tenant_id=? and current_grant.membership_id=? and current_grant.event_id=related.event_id
            )
          )
        )
        """;
    /** 회차 수로 R을 계산하는 다회차 후보 모델입니다. */
    public static final String SCORE_VERSION="score-v2-exp2-multi-performance-recurrence";
    public static final String EXP3_SCORE_VERSION="score-v3-exp3-continuity";
    public static final String EXP3_PROJECTION_VERSION="projection-v3-exp3-continuity-ipwindow-2offset";
    /** 보충 사전등록 1절: 평가 전용 exp3 기능 단계와 projection의 고정 대응입니다. 기본 단계는 전체 exp3입니다. */
    public static final String EXP3_E1_PROJECTION_VERSION="projection-v3-exp3-e1-ipwindow-purchase-0offset";
    public static final String EXP3_E1_E2_PROJECTION_VERSION="projection-v3-exp3-e1-e2-ipwindow-purchase-0offset";
    public static final String DEFAULT_EXP3_STAGE="E1_E2_E3";
    static final Map<String,String> EXP3_STAGE_PROJECTIONS=Map.of("E1",EXP3_E1_PROJECTION_VERSION,
            "E1_E2",EXP3_E1_E2_PROJECTION_VERSION,DEFAULT_EXP3_STAGE,EXP3_PROJECTION_VERSION);

    /** projection으로 실행한 exp3 기능 단계를 찾습니다. exp3 projection이 아니면 null입니다. */
    static String exp3StageOf(String projectionVersion){
        return EXP3_STAGE_PROJECTIONS.entrySet().stream().filter(entry->entry.getValue().equals(projectionVersion))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }
    static final String EXP2_PROJECTION_VERSION="projection-v2.2-exp2-ipwindow-softhub";
    /** event 수로 R을 계산하던 퇴역 모델입니다. 저장된 실행은 읽기만 하고 다시 실행하지 않습니다. */
    public static final String RETIRED_SCORE_VERSION="score-v2-exp2-multi-event-recurrence";
    static final String COCLUSTER="stable_account_cocluster";
    static final Set<String> STRONG_SIGNALS=Set.of("refund_account_hash","phone_hash","device_id_hash","address_hash");
    static final Set<String> RELATIONSHIP_TYPES=Set.of("refund_account_hash","phone_hash","device_id_hash","address_hash",COCLUSTER);
    static final Set<String> IP_NETWORK_TYPES=Set.of("RESIDENTIAL","CORPORATE_EDU","DATACENTER_PROXY","UNKNOWN","MOBILE_CGNAT");
    static final Set<String> EXP2_SIGNALS=Set.of("refund_account_hash","phone_hash","device_id_hash","address_hash","payment_hash",
            "ip_window:RESIDENTIAL","ip_window:CORPORATE_EDU","ip_window:DATACENTER_PROXY","ip_window:UNKNOWN","ip_window:MOBILE_CGNAT");
    static final Set<String> EXP3_SIGNALS=Set.of("refund_account_hash","phone_hash","device_id_hash","address_hash","payment_hash",
            "ip_window:RESIDENTIAL","ip_window:CORPORATE_EDU","ip_window:DATACENTER_PROXY","ip_window:UNKNOWN","ip_window:MOBILE_CGNAT",
            "REBOOK_CHAIN","RESOURCE_CONTINUITY");
    private static final Set<String> EVIDENCE_REASON_CODES=Set.of("SHARED_REFUND_ACCOUNT","SHARED_PHONE","SHARED_DEVICE",
            "SHARED_ADDRESS","IP_SAME_WINDOW","REPEATED_PERFORMANCES","REBOOK_CHAIN","RESOURCE_CONTINUITY","HIGH_QUANTITY");
    static final Set<String> UNAVAILABLE_SIGNALS=Set.of("refund_account_hash","phone_hash","device_id_hash","address_hash","payment_hash","ip_window","E2_RESOURCE_RETENTION_UNVERIFIED");
    static final int IP_WINDOW_SECONDS=600;
    /**
     * Data의 {@code ip_window_token}과 같은 600초 구간입니다. Data는 UTC 구매 시각의 정수 epoch 초를 600으로 나눈 몫을 쓰며,
     * purchased_at은 UTC DATETIME이므로 세션 시간대와 무관한 TIMESTAMPDIFF로 같은 값을 만듭니다.
     */
    public static final String IP_WINDOW_BUCKET_SQL="(timestampdiff(second,'1970-01-01 00:00:00',%s) div "+IP_WINDOW_SECONDS+")";

    /** {@link #IP_WINDOW_BUCKET_SQL}과 같은 구간을 Java에서 계산합니다. 경계 시각 벡터 테스트의 기준입니다. */
    static long ipWindowBucket(java.time.LocalDateTime utcPurchasedAt) {
        return Math.floorDiv(utcPurchasedAt.toEpochSecond(ZoneOffset.UTC), IP_WINDOW_SECONDS);
    }

    private final JdbcTemplate jdbc; private final TransactionTemplate tx; private final CandidatePipelineAccess access; private final FastApiAdapter data;
    private final BulkLedgerUploadStorage storage;
    private final boolean enabled; private final boolean cancelledTicketTransferEnabled; private final boolean exp3QuantityEvidenceEnabled; private final boolean exp3ModelEnabled;
    /** 격리 평가 환경에서만 켜는 설정입니다. 꺼져 있으면 기능 단계와 기준 시각 지정 요청을 거절합니다. */
    @Value("${ticket-defender.multi-event-investigation.evaluation-options.enabled:false}") private boolean evaluationOptionsEnabled=false;
    private final Set<String> approvedSupplierNamespaces; private final ObjectMapper json=JsonMapper.builder().build();
    @Value("${ticket-defender.bulk-ledger-upload.max-bytes:1073741824}") private long maxArtifactBytes=DEFAULT_MAX_ARTIFACT_BYTES;
    @Autowired
    public MultiEventInvestigationService(JdbcTemplate jdbc,TransactionTemplate tx,CandidatePipelineAccess access,FastApiAdapter data,
            BulkLedgerUploadStorage storage,
            @Value("${ticket-defender.multi-event-investigation.enabled:false}") boolean enabled,
            @Value("${ticket-defender.multi-event-investigation.approved-supplier-namespaces:}") String approvedSupplierNamespaces,
            @Value("${ticket-defender.bulk-ledger-upload.cancelled-ticket-transfer.enabled:false}") boolean cancelledTicketTransferEnabled,
            @Value("${ticket-defender.multi-event-investigation.exp3-quantity-evidence.enabled:false}") boolean exp3QuantityEvidenceEnabled,
            @Value("${ticket-defender.multi-event-investigation.exp3.enabled:false}") boolean exp3ModelEnabled){
        this.jdbc=jdbc;this.tx=tx;this.access=access;this.data=data;this.storage=storage;this.enabled=enabled;
        this.cancelledTicketTransferEnabled=cancelledTicketTransferEnabled;
        this.exp3QuantityEvidenceEnabled=exp3QuantityEvidenceEnabled;
        this.exp3ModelEnabled=exp3ModelEnabled;
        this.approvedSupplierNamespaces=approvedSupplierNamespaces==null?Set.of():java.util.Arrays.stream(approvedSupplierNamespaces.split(","))
                .map(String::trim).filter(value->!value.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    MultiEventInvestigationService(JdbcTemplate jdbc,TransactionTemplate tx,CandidatePipelineAccess access,FastApiAdapter data,
            boolean enabled,String approvedSupplierNamespaces){
        this(jdbc,tx,access,data,null,enabled,approvedSupplierNamespaces,false,false,false);
    }

    MultiEventInvestigationService(JdbcTemplate jdbc,TransactionTemplate tx,CandidatePipelineAccess access,FastApiAdapter data,
            boolean enabled,String approvedSupplierNamespaces,boolean cancelledTicketTransferEnabled){
        this(jdbc,tx,access,data,null,enabled,approvedSupplierNamespaces,cancelledTicketTransferEnabled,false,false);
    }

    MultiEventInvestigationService(JdbcTemplate jdbc,TransactionTemplate tx,CandidatePipelineAccess access,FastApiAdapter data,
            boolean enabled,String approvedSupplierNamespaces,boolean cancelledTicketTransferEnabled,boolean exp3QuantityEvidenceEnabled){
        this(jdbc,tx,access,data,null,enabled,approvedSupplierNamespaces,cancelledTicketTransferEnabled,exp3QuantityEvidenceEnabled,false);
    }

    @Scheduled(fixedDelayString="${ticket-defender.multi-event-investigation.worker-delay:PT30S}") public void scheduled(){if(enabled){expireExhaustedLeases();consumeOne();}}
    public void consumeOne(){
        if(!enabled)return;
        Claim claim=tx.execute(x->claim());
        if(claim==null)return;
        String stage="LOAD_RUN_INPUT";
        try {
            RunInput input=runInput(claim);
            stage="VALIDATE_SCORE_VERSION";
            if(!Set.of(SCORE_VERSION,EXP3_SCORE_VERSION).contains(input.scoreVersion())) throw new Blocked("SCORE_VERSION_RETIRED");
            if(claim.dataJobId()==null){
                if(claim.artifactId()==null){stage="PREPARE_ARTIFACT";prepareArtifact(claim);}
                else {stage="REGISTER_DATA_JOB";registerArtifact(claim);}
            } else {stage="POLL_DATA_JOB";pollAndCollect(claim);}
        } catch(FastApiResponseContractException e){
            // 계약 위반 메시지는 코드에 고정된 문장이며 Data 응답 값이나 HMAC을 포함하지 않습니다.
            log.warn("Multi-event Data contract rejected runId={} stage={} reason={}",claim.id(),stage,e.getMessage());
            finish(claim,"BLOCKED","DATA_CONTRACT_INVALID");
        }
        catch(BulkLedgerUploadStorage.InvalidObject|BulkLedgerUploadStorage.ObjectChanged e){
            log.warn("Multi-event artifact rejected runId={} stage={} exceptionType={}",claim.id(),stage,e.getClass().getSimpleName());
            finish(claim,"BLOCKED","MULTI_EVENT_ARTIFACT_INVALID");
        }
        catch(BulkLedgerUploadStorage.Unavailable|org.springframework.web.client.ResourceAccessException|org.springframework.web.client.HttpServerErrorException e){finish(claim,"RETRYABLE","DATA_UNAVAILABLE");}
        catch(HttpClientErrorException e){if(isDataQueueFull(e))markQueueFullPending(claim);else finish(claim,"BLOCKED","DATA_CONTRACT_INVALID");}
        catch(Blocked e){finish(claim,"BLOCKED",e.code);}
        catch(RuntimeException e){
            Throwable root=e;
            while(root.getCause()!=null&&root.getCause()!=root)root=root.getCause();
            String exceptionType=root.getClass().getSimpleName();
            String errorCode=root instanceof SQLException sql&&sql.getSQLState()!=null&&sql.getSQLState().matches("[A-Z0-9]{5}")
                    ?"SQLSTATE_"+sql.getSQLState():"MULTI_EVENT_ANALYSIS_FAILED";
            log.warn("Multi-event analysis failed runId={} stage={} exceptionType={} errorCode={}",
                    claim.id(),stage,exceptionType,errorCode);
            finish(claim,"FAILED","MULTI_EVENT_ANALYSIS_FAILED");
        }
    }

    boolean isDataQueueFull(HttpClientErrorException error){
        if(error.getStatusCode().value()!=429)return false;
        try {
            var detail=json.readTree(error.getResponseBodyAsByteArray()).path("detail");
            var code=detail.path("code");
            return code.isString()&&"MULTI_EVENT_JOB_QUEUE_FULL".equals(code.stringValue());
        } catch(RuntimeException invalidErrorBody){return false;}
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Accepted create(String idempotencyKey, CreateRequest input) {
        if (!enabled) throw incomplete("MULTI_EVENT_DISABLED");
        if (idempotencyKey==null||idempotencyKey.isBlank()||idempotencyKey.length()>128||input==null||input.eventIds()==null||input.eventIds().isEmpty()||input.eventIds().size()>50
                ||input.analysisStartAt()==null||input.analysisEndAt()==null||!input.analysisEndAt().isAfter(input.analysisStartAt())||input.analysisEndAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC)))
            throw invalid();
        if(input.eventIds().stream().anyMatch(java.util.Objects::isNull)) throw invalid();
        var ids=input.eventIds().stream().distinct().sorted().toList(); if(ids.isEmpty()) throw invalid();
        if(input.performanceSelections()!=null&&input.performanceSelections().stream().anyMatch(selection->selection==null||selection.eventId()==null||selection.performanceIds()==null||selection.performanceIds().stream().anyMatch(java.util.Objects::isNull)||selection.performanceIds().size()!=Set.copyOf(selection.performanceIds()).size())) throw invalid();
        Map<UUID,Set<UUID>> selectionMap=input.performanceSelections()==null?Map.of():input.performanceSelections().stream()
                .collect(Collectors.toMap(PerformanceSelection::eventId,selection->Set.copyOf(selection.performanceIds()),(left,right)->{throw invalid();}));
        if(!ids.containsAll(selectionMap.keySet())||selectionMap.values().stream().mapToInt(Set::size).sum()>500) throw invalid();
        CandidatePipelineAccess.Scope first=access.event(ids.getFirst(),ROLES);
        for(UUID event:ids){var scope=access.event(event,ROLES);if(!first.tenantId().equals(scope.tenantId())||!first.membershipId().equals(scope.membershipId()))throw notFound();}
        List<Scope> scopes=new ArrayList<>();
        for(UUID event:ids){
            Set<UUID> selected=selectionMap.getOrDefault(event,Set.of());
            List<Scope> chosen=heads(first.tenantId(),event,selected);
            if(!selected.isEmpty()&&chosen.size()!=selected.size()) throw notFound();
            if(chosen.isEmpty()) throw incomplete("MULTI_EVENT_PUBLISHED_SCOPE_MISSING");
            scopes.addAll(chosen);
            if(scopes.size()>500) throw incomplete("MULTI_EVENT_SCOPE_LIMIT_EXCEEDED");
        }
        // 같은 공연의 다른 회차도 반복 근거이므로 event 수가 아니라 서로 다른 회차 수를 확인합니다.
        if(scopes.stream().map(Scope::performanceId).distinct().count()<2) throw incomplete("MULTI_EVENT_PERFORMANCE_SCOPE_REQUIRED");
        String supplier=scopes.getFirst().supplierNamespace(); if(scopes.stream().anyMatch(s->!supplier.equals(s.supplierNamespace()))) throw incomplete("MULTI_EVENT_SUPPLIER_MIXED");
        if(!approvedSupplierNamespaces.contains(supplier)) throw incomplete("MULTI_EVENT_SUPPLIER_NOT_APPROVED");
        if(scopes.stream().anyMatch(scope->scope.sourceBatchId()==null||scope.sourceBatchId().isBlank())) throw incomplete("MULTI_EVENT_SOURCE_BATCH_UNAVAILABLE");
        IdentityContract contract=identity(scopes); if(contract==null) throw incomplete("MULTI_EVENT_IDENTITY_CONTRACT_UNAVAILABLE");
        String scoreVersion=input.scoreVersion()==null?SCORE_VERSION:input.scoreVersion();
        // 평가 전용 선택값(기능 단계, 기준 시각)은 격리 평가 환경 설정이 켜진 경우에만 받습니다.
        boolean evaluationOptions=input.featureStage()!=null||input.analysisAsOf()!=null;
        if(evaluationOptions&&!evaluationOptionsEnabled) throw incomplete("EVALUATION_OPTIONS_DISABLED");
        String featureStage=null;
        String projectionVersion;
        if(EXP3_SCORE_VERSION.equals(scoreVersion)){
            featureStage=input.featureStage()==null?DEFAULT_EXP3_STAGE:input.featureStage();
            projectionVersion=EXP3_STAGE_PROJECTIONS.get(featureStage);
        } else {
            if(input.featureStage()!=null&&!"EXP2".equals(input.featureStage()))throw invalid();
            projectionVersion=projectionVersion(scoreVersion);
            if(projectionVersion!=null)featureStage="EXP2";
        }
        if(projectionVersion==null)throw invalid();
        OffsetDateTime now=OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime requestedAsOf=input.analysisAsOf()==null?null:input.analysisAsOf().withOffsetSameInstant(ZoneOffset.UTC);
        if(requestedAsOf!=null&&(requestedAsOf.isBefore(input.analysisEndAt())||requestedAsOf.isAfter(now)))throw invalid();
        if(EXP3_SCORE_VERSION.equals(scoreVersion)){
            if(!exp3ModelEnabled)throw incomplete("EXP3_ANALYSIS_DISABLED");
            if(!cancelledTicketTransferEnabled||!exp3QuantityEvidenceEnabled)
                throw incomplete("EXP3_INPUT_CONTRACT_DISABLED");
        }
        String canonical=canonicalLedgerVersionRows(scopes);
        String ledgerDigest=CandidatePipelineSupport.sha256("MEI_LEDGER_VERSION_SET",canonical);
        String policySnapshotSet=scopes.stream().sorted(Comparator.comparing((Scope s)->s.eventId().toString()).thenComparing(s->s.performanceId().toString())).map(s->s.eventId()+"|"+s.performanceId()+"|"+(s.policySnapshotId()==null?"UNAVAILABLE":s.policySnapshotId())).reduce((a,b)->a+"\n"+b).orElse("");
        String requestDigest=evaluationOptions
                ?CandidatePipelineSupport.sha256("MEI_REQUEST",ledgerDigest,policySnapshotSet,supplier,contract.purpose(),contract.keyVersion(),input.analysisStartAt().toInstant().toString(),input.analysisEndAt().toInstant().toString(),scoreVersion,projectionVersion,
                        "EVALUATION",featureStage,requestedAsOf==null?"REQUEST_TIME":requestedAsOf.toInstant().toString())
                :CandidatePipelineSupport.sha256("MEI_REQUEST",ledgerDigest,policySnapshotSet,supplier,contract.purpose(),contract.keyVersion(),input.analysisStartAt().toInstant().toString(),input.analysisEndAt().toInstant().toString(),scoreVersion,projectionVersion);
        String keyDigest=CandidatePipelineSupport.sha256("MEI_IDEMPOTENCY",first.tenantId().toString(),first.membershipId().toString(),idempotencyKey);
        // 평가 세트는 모델 사이 E2 보유기간 판정 기준을 같게 하려고 지정한 T_asOf를 쓰고, 그 밖에는 요청 시각을 씁니다.
        OffsetDateTime analysisAsOf=requestedAsOf==null?now:requestedAsOf;
        String storedStage=featureStage;
        return tx.execute(status->{
            List<Existing> existing=jdbc.query("select id,request_digest,status from td_multi_event_investigation_runs where tenant_id=? and requester_membership_id=? and idempotency_key_digest=?",(rs,n)->new Existing(uuid(rs.getString(1)),rs.getString(2),rs.getString(3)),first.tenantId().toString(),first.membershipId().toString(),keyDigest);
            if(!existing.isEmpty()) { Existing replay=existing.getFirst(); if(!requestDigest.equals(replay.requestDigest())) throw incomplete("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_REQUEST"); return new Accepted(replay.id(),true,replay.status()); }
            UUID run=UUID.randomUUID();
            jdbc.update("insert into td_multi_event_investigation_runs(id,tenant_id,requester_membership_id,idempotency_key_digest,request_digest,ledger_version_set_digest,supplier_namespace,hmac_purpose,hmac_key_version,score_version,projection_version,feature_stage,analysis_as_of,analysis_start_at,analysis_end_at,status,created_at,updated_at) values(?,?,?,?,?,?,?,'TRACK1_CONNECTION',?,?,?,?,?,?,?,'PENDING',utc_timestamp(6),utc_timestamp(6))",run.toString(),first.tenantId().toString(),first.membershipId().toString(),keyDigest,requestDigest,ledgerDigest,supplier,contract.keyVersion(),scoreVersion,projectionVersion,storedStage,java.sql.Timestamp.from(analysisAsOf.toInstant()),java.sql.Timestamp.from(input.analysisStartAt().toInstant()),java.sql.Timestamp.from(input.analysisEndAt().toInstant()));
            for(Scope value:scopes) jdbc.update("insert into td_multi_event_investigation_scopes(run_id,tenant_id,event_id,performance_id,ledger_version_id,external_event_ref,source_batch_id,policy_snapshot_id) values(?,?,?,?,?,?,?,?)",run.toString(),first.tenantId().toString(),value.eventId().toString(),value.performanceId().toString(),value.versionId().toString(),value.externalEventRef(),value.sourceBatchId(),value.policySnapshotId()==null?null:value.policySnapshotId().toString());
            return new Accepted(run,false,"PENDING");
        });
    }

    public List<ModelOption> availableModels(UUID eventId){
        access.event(eventId,ROLES);
        boolean multiEventAvailable=enabled;
        boolean exp3Available=multiEventAvailable&&exp3ModelEnabled&&cancelledTicketTransferEnabled&&exp3QuantityEvidenceEnabled;
        return List.of(
                new ModelOption(SCORE_VERSION,EXP2_PROJECTION_VERSION,multiEventAvailable,multiEventAvailable?null:"MULTI_EVENT_DISABLED"),
                new ModelOption(EXP3_SCORE_VERSION,EXP3_PROJECTION_VERSION,exp3Available,
                        exp3Available?null:!exp3ModelEnabled?"EXP3_ANALYSIS_DISABLED":"EXP3_INPUT_CONTRACT_DISABLED"));
    }

    private static String projectionVersion(String scoreVersion){
        if(SCORE_VERSION.equals(scoreVersion))return EXP2_PROJECTION_VERSION;
        if(EXP3_SCORE_VERSION.equals(scoreVersion))return EXP3_PROJECTION_VERSION;
        return null;
    }

    public Page<Run> list(UUID eventId,int page,int pageSize){
        validPage(page,pageSize);var scope=access.event(eventId,ROLES);
        String sql="select r.id,r.status,r.failure_code,r.ledger_version_set_digest,r.score_version,r.projection_version,r.analysis_algorithm_version,r.analysis_as_of,r.analysis_start_at,r.analysis_end_at,r.created_at,r.updated_at,r.completed_at from td_multi_event_investigation_runs r where r.tenant_id=? and exists (select 1 from td_multi_event_investigation_scopes anchor where anchor.run_id=r.id and anchor.event_id=?) and "+FULL_SCOPE_AUTHORIZATION+" order by r.created_at desc,r.id limit ? offset ?";
        List<Run> rows=jdbc.query(sql,(rs,n)->new Run(uuid(rs.getString(1)),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),time(rs,8),time(rs,9),time(rs,10),time(rs,11),time(rs,12),nullableTime(rs,13)),scope.tenantId().toString(),eventId.toString(),scope.tenantId().toString(),scope.membershipId().toString(),pageSize+1,page*pageSize);
        authorizeAllRunEvents(scope, rows);
        return page(rows,page,pageSize);
    }
    public Page<ScopeView> available(UUID eventId,int page,int pageSize){validPage(page,pageSize);var scope=access.event(eventId,ROLES);List<ScopeView> rows=jdbc.query("select h.event_id,h.performance_id,h.version_id,e.external_event_ref,v.source_batch_id from td_bulk_ledger_publication_heads h join td_bulk_ledger_versions v on v.id=h.version_id and v.status='PUBLISHED' join events e on e.id=h.event_id and e.tenant_id=h.tenant_id where h.tenant_id=? and h.event_id=? order by h.performance_id limit ? offset ?",(rs,n)->new ScopeView(uuid(rs.getString(1)),uuid(rs.getString(2)),uuid(rs.getString(3)),rs.getString(4),rs.getString(5)),scope.tenantId().toString(),eventId.toString(),pageSize+1,page*pageSize);return page(rows,page,pageSize);}
    public Run get(UUID eventId,UUID runId){
        var scope=access.event(eventId,ROLES);
        String sql="select r.id,r.status,r.failure_code,r.ledger_version_set_digest,r.score_version,r.projection_version,r.analysis_algorithm_version,r.analysis_as_of,r.analysis_start_at,r.analysis_end_at,r.created_at,r.updated_at,r.completed_at from td_multi_event_investigation_runs r where r.id=? and r.tenant_id=? and exists (select 1 from td_multi_event_investigation_scopes anchor where anchor.run_id=r.id and anchor.event_id=?) and "+FULL_SCOPE_AUTHORIZATION;
        Run run=jdbc.query(sql,(rs,n)->new Run(uuid(rs.getString(1)),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),time(rs,8),time(rs,9),time(rs,10),time(rs,11),time(rs,12),nullableTime(rs,13)),runId.toString(),scope.tenantId().toString(),eventId.toString(),scope.tenantId().toString(),scope.membershipId().toString()).stream().findFirst().orElseThrow(MultiEventInvestigationService::notFound);
        authorizeRunEvents(scope,runId);
        return run;
    }
    private record Exp4Context(UUID jobId, Exp4ReviewDto.Binding binding) { }
    private Exp4Context exp4Context(UUID eventId, UUID runId, String cursor, int limit) {
        if (limit < 1 || limit > 500 || cursor != null && !cursor.matches("[0-9]{1,10}")) throw invalid();
        Run run = get(eventId, runId); // Includes current grants for every event in the run.
        requireCompleted(run);
        if (!EXP3_SCORE_VERSION.equals(run.scoreVersion()) || !EXP3_PROJECTION_VERSION.equals(run.projectionVersion()))
            throw incomplete("EXP4_REQUIRES_FULL_EXP3");
        var actor = access.event(eventId, ROLES);
        Exp4Context context = jdbc.queryForObject("select data_job_id,tenant_id,supplier_namespace,ledger_version_set_digest,hmac_key_version from td_multi_event_investigation_runs where id=? and tenant_id=? and status='COMPLETED' and score_version='score-v3-exp3-continuity' and projection_version='projection-v3-exp3-continuity-ipwindow-2offset' and (feature_stage is null or feature_stage='E1_E2_E3')",
                (rs,n) -> new Exp4Context(rs.getString(1) == null ? null : uuid(rs.getString(1)), new Exp4ReviewDto.Binding(uuid(rs.getString(2)), rs.getString(3), rs.getString(4), rs.getString(5))),
                runId.toString(), actor.tenantId().toString());
        if (context == null || context.jobId() == null) throw incomplete("EXP4_DATA_JOB_UNAVAILABLE");
        exp4Check(Objects.equals(run.ledgerVersionSetDigest(), context.binding().ledgerVersionSetDigest()));
        return context;
    }
    private static void exp4Check(boolean valid) {
        if (!valid) throw new CaseApiException(HttpStatus.BAD_GATEWAY, "EXP4_DATA_CONTRACT_INVALID");
    }
    private static <T> T exp4Call(java.util.function.Supplier<T> call) {
        try { return call.get(); }
        catch (org.springframework.web.client.RestClientResponseException error) {
            int status = error.getStatusCode().value();
            if (status == 404) throw new CaseApiException(HttpStatus.NOT_FOUND, "EXP4_DATA_NOT_FOUND");
            if (status == 409) throw incomplete("EXP4_DATA_NOT_READY");
            if (status == 422) throw new CaseApiException(HttpStatus.UNPROCESSABLE_ENTITY, "EXP4_DATA_REJECTED");
            throw new CaseApiException(status >= 500 ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_GATEWAY, "EXP4_DATA_UNAVAILABLE");
        } catch (org.springframework.web.client.RestClientException error) {
            throw new CaseApiException(HttpStatus.SERVICE_UNAVAILABLE, "EXP4_DATA_UNAVAILABLE");
        } catch (FastApiResponseContractException | com.ticket.defender_core.adapter.out.api.FastApiAuthenticationConfigurationException error) {
            throw new CaseApiException(HttpStatus.BAD_GATEWAY, "EXP4_DATA_CONTRACT_INVALID");
        }
    }
    private static void exp4Envelope(Exp4Context ctx, UUID job, String digest, String version, String grouping,
            String requestedCursor, String returnedCursor, String next, Integer total, List<?> records, int limit) {
        exp4Check(ctx.jobId().equals(job) && ctx.binding().ledgerVersionSetDigest().equals(digest)
                && Exp4ReviewDto.SCORE_VERSION.equals(version) && Exp4ReviewDto.GROUPING_VERSION.equals(grouping)
                && Objects.equals(requestedCursor, returnedCursor) && total != null && total >= 0 && records != null);
        long offset = requestedCursor == null ? 0 : Long.parseLong(requestedCursor);
        exp4Check(offset <= total && records.size() == Math.min(limit, total - offset) && records.stream().allMatch(Objects::nonNull));
        long end = offset + records.size();
        exp4Check(next == null ? end == total : next.matches("[0-9]{1,10}") && Long.parseLong(next) == end && end < total);
    }
    private static boolean exp4Score(Double value) { return value != null && Double.isFinite(value) && value >= 0 && value <= 1; }
    private static boolean exp4Candidate(String id) { return id != null && id.matches("multi-[a-f0-9]{64}"); }
    private static void exp4ReviewId(String id) { if (id == null || !id.matches("review-[a-f0-9]{64}")) throw invalid(); }
    public Exp4ReviewDto.Page<Exp4ReviewDto.ReviewUnit> exp4ReviewUnits(UUID eventId, UUID runId, String cursor, int limit) {
        var ctx = exp4Context(eventId, runId, cursor, limit);
        var page = exp4Call(() -> data.exp4ReviewUnits(ctx.jobId(), ctx.binding(), cursor, limit));
        exp4Check(page != null);
        exp4Envelope(ctx, page.jobId(), page.ledgerVersionSetDigest(), page.scoreVersion(), page.groupingVersion(), cursor, page.cursor(), page.nextCursor(), page.totalCount(), page.records(), limit);
        long rank = cursor == null ? 1 : Long.parseLong(cursor) + 1;
        Set<String> ids = new HashSet<>();
        for (var unit : page.records()) {
            exp4Check(unit.candidateId() != null && unit.candidateId().matches("review-[a-f0-9]{64}") && ids.add(unit.candidateId())
                    && unit.rank() != null && unit.rank() == rank++ && exp4Score(unit.score()) && exp4Score(unit.v1Score())
                    && Exp4ReviewDto.SCORE_VERSION.equals(unit.scoreVersion()) && Exp4ReviewDto.SCORE_MEANING.equals(unit.scoreMeaning())
                    && Exp4ReviewDto.BAND_MEANING.equals(unit.priorityBandMeaning()) && unit.priorityBand() != null
                    && Set.of("HIGH","MEDIUM","LOW").contains(unit.priorityBand()) && unit.sourceCandidateIds() != null
                    && !unit.sourceCandidateIds().isEmpty() && unit.sourceCandidateIds().stream().allMatch(MultiEventInvestigationService::exp4Candidate)
                    && new HashSet<>(unit.sourceCandidateIds()).size() == unit.sourceCandidateIds().size()
                    && unit.sourceCandidateIds().getFirst().equals(unit.representativeCandidateId()) && unit.sourceScores() != null
                    && unit.sourceScores().size() == unit.sourceCandidateIds().size());
            for (int i=0;i<unit.sourceScores().size();i++) {
                var source = unit.sourceScores().get(i);
                exp4Check(source != null && unit.sourceCandidateIds().get(i).equals(source.candidateId()) && exp4Score(source.score()));
            }
            exp4Check(unit.v1Score().equals(unit.sourceScores().stream().map(Exp4ReviewDto.SourceScore::score).max(Double::compare).orElseThrow()));
            exp4Check(Objects.equals(unit.kind(), unit.sourceCandidateIds().size() > 1 ? "COMPOSITE_REVIEW_SCOPE" : "SINGLE_CANDIDATE_REVIEW_SCOPE"));
            var b = unit.scoreBreakdownV2();
            exp4Check(b != null && exp4Score(b.sourceScore()) && b.sourceScore().equals(unit.v1Score()) && exp4Score(b.verifiedExcessAccountFraction()));
            Integer[] counts = {b.memberCount(), b.accountsWithVerifiedQuantity(), b.accountsWithVerifiedExcess(), b.accountsWithRepeatedVerifiedExcess(),
                    b.verifiedActiveAccountScopePairs(), b.verifiedExcessAccountScopePairs(), b.sourceScopeCount(), b.verifiedScopeCount()};
            exp4Check(java.util.Arrays.stream(counts).allMatch(v -> v != null && v >= 0));
            exp4Check(b.memberCount() >= 2 && b.sourceScopeCount() >= 1 && b.verifiedScopeCount() <= b.sourceScopeCount()
                    && b.accountsWithVerifiedQuantity() <= b.memberCount() && b.accountsWithVerifiedExcess() <= b.accountsWithVerifiedQuantity()
                    && b.accountsWithRepeatedVerifiedExcess() <= b.accountsWithVerifiedExcess() && b.quantityEvidenceStatus() != null
                    && Set.of("UNAVAILABLE","PARTIAL_OBSERVED_LOWER_BOUND","COMPLETE_SOURCE_SCOPE_EVIDENCE").contains(b.quantityEvidenceStatus()));
        }
        return new Exp4ReviewDto.Page<>(runId, page.ledgerVersionSetDigest(), page.scoreVersion(), page.groupingVersion(), page.cursor(), page.nextCursor(), page.totalCount(), null, page.records());
    }
    public Exp4ReviewDto.Page<Exp4ReviewDto.Member> exp4Members(UUID eventId, UUID runId, String reviewId, String cursor, int limit) {
        exp4ReviewId(reviewId);
        var ctx = exp4Context(eventId, runId, cursor, limit);
        var page = exp4Call(() -> data.exp4Members(ctx.jobId(), reviewId, ctx.binding(), cursor, limit));
        exp4Check(page != null && reviewId.equals(page.candidateId()));
        exp4Envelope(ctx, page.jobId(), page.ledgerVersionSetDigest(), page.scoreVersion(), page.groupingVersion(), cursor, page.cursor(), page.nextCursor(), page.totalCount(), page.records(), limit);
        exp4Check(page.records().stream().allMatch(v -> v.matches("[a-f0-9]{64}")) && new HashSet<>(page.records()).size() == page.records().size());
        var members = page.records().stream().map(value -> new Exp4ReviewDto.Member(CandidatePipelineSupport.sha256("MEI_MEMBER", runId.toString(), reviewId, value).substring(0,24))).toList();
        return new Exp4ReviewDto.Page<>(runId, page.ledgerVersionSetDigest(), page.scoreVersion(), page.groupingVersion(), page.cursor(), page.nextCursor(), page.totalCount(), reviewId, members);
    }
    public Exp4ReviewDto.Page<MultiEventAnalysisDto.CandidateSummary> exp4Sources(UUID eventId, UUID runId, String reviewId, String cursor, int limit) {
        exp4ReviewId(reviewId);
        var ctx = exp4Context(eventId, runId, cursor, limit);
        var page = exp4Call(() -> data.exp4Sources(ctx.jobId(), reviewId, ctx.binding(), cursor, limit));
        exp4Check(page != null && reviewId.equals(page.candidateId()));
        exp4Envelope(ctx, page.jobId(), page.ledgerVersionSetDigest(), page.scoreVersion(), page.groupingVersion(), cursor, page.cursor(), page.nextCursor(), page.totalCount(), page.records(), limit);
        exp4Check(page.records().stream().allMatch(source -> exp4Candidate(source.candidateId()) && EXP3_SCORE_VERSION.equals(source.scoreVersion())));
        return new Exp4ReviewDto.Page<>(runId, page.ledgerVersionSetDigest(), page.scoreVersion(), page.groupingVersion(), page.cursor(), page.nextCursor(), page.totalCount(), reviewId, page.records());
    }

    public Page<Candidate> candidates(UUID eventId,UUID runId,int page,int pageSize){
        validPage(page,pageSize);requireCompleted(get(eventId,runId));
        List<Candidate> rows=jdbc.query("""
                select candidate_id,priority_band,investigation_score,baseline_max_score,distinct_account_count,
                  distinct_event_count,distinct_performance_count,verified_relationship_count,score_breakdown_json,
                  available_signals_json,excluded_signals_json,unavailable_signals_json,normal_sharing_json,
                  family_id,parent_candidate_id,child_count,family_score,reasons_json
                from td_multi_event_investigation_candidates where run_id=?
                order by investigation_score desc,candidate_id limit ? offset ?
                """,(rs,n)->candidate(rs),runId.toString(),pageSize+1,page*pageSize);
        return page(rows,page,pageSize);
    }
    public Page<CandidateFamily> candidateFamilies(UUID eventId,UUID runId,int page,int pageSize){
        validPage(page,pageSize);requireCompleted(get(eventId,runId));
        List<FamilyKey> keys=jdbc.query("""
                select coalesce(family_id,candidate_id) family_id,
                  max(coalesce(family_score,investigation_score)) family_score
                from td_multi_event_investigation_candidates where run_id=?
                group by coalesce(family_id,candidate_id)
                order by max(coalesce(family_score,investigation_score)) desc,coalesce(family_id,candidate_id)
                limit ? offset ?
                """,(rs,n)->new FamilyKey(rs.getString(1),rs.getDouble(2)),runId.toString(),pageSize+1,page*pageSize);
        boolean next=keys.size()>pageSize;
        if(next)keys=keys.subList(0,pageSize);
        List<CandidateFamily> families=new ArrayList<>();
        for(FamilyKey key:keys){
            List<Candidate> members=jdbc.query("""
                    select candidate_id,priority_band,investigation_score,baseline_max_score,distinct_account_count,
                      distinct_event_count,distinct_performance_count,verified_relationship_count,score_breakdown_json,
                      available_signals_json,excluded_signals_json,unavailable_signals_json,normal_sharing_json,
                      coalesce(family_id,candidate_id) family_id,parent_candidate_id,coalesce(child_count,0) child_count,
                      coalesce(family_score,investigation_score) family_score,reasons_json
                    from td_multi_event_investigation_candidates where run_id=? and coalesce(family_id,candidate_id)=?
                    order by investigation_score desc,candidate_id
                    """,(rs,n)->candidate(rs),runId.toString(),key.familyId());
            families.add(new CandidateFamily(key.familyId(),key.familyScore(),members));
        }
        return new Page<>(families,page,pageSize,next);
    }
    private Candidate candidate(ResultSet rs)throws java.sql.SQLException{
        return new Candidate(rs.getString(1),rs.getString(2),rs.getDouble(3),(Double)rs.getObject(4),rs.getInt(5),
                rs.getInt(6),rs.getInt(7),rs.getInt(8),rs.getString(9),rs.getString(10),rs.getString(11),rs.getString(12),
                rs.getString(13),rs.getString(14),rs.getString(15),rs.getInt(16),(Double)rs.getObject(17),readReasons(rs.getString(18)));
    }
    private List<MultiEventAnalysisDto.EvidenceReason> readReasons(String value){
        if(value==null)return List.of();
        try{return List.of(json.readValue(value,MultiEventAnalysisDto.EvidenceReason[].class));}
        catch(Exception e){throw new Blocked("RESULT_REASON_SERIALIZATION_INVALID");}
    }
    public Page<Member> members(UUID eventId,UUID runId,String candidateId,int page,int pageSize){validPage(page,pageSize);requireCompleted(get(eventId,runId));if(candidateId==null||!candidateId.matches("multi-[a-f0-9]{64}"))throw invalid();int found=jdbc.queryForObject("select count(*) from td_multi_event_investigation_candidates where run_id=? and candidate_id=?",Integer.class,runId.toString(),candidateId);if(found!=1)throw notFound();List<Member> rows=jdbc.query("select account_reference_hmac from td_multi_event_investigation_members where run_id=? and candidate_id=? order by account_reference_hmac limit ? offset ?",(rs,n)->new Member(CandidatePipelineSupport.sha256("MEI_MEMBER",runId.toString(),candidateId,rs.getString(1)).substring(0,24)),runId.toString(),candidateId,pageSize+1,page*pageSize);return page(rows,page,pageSize);}
    public Page<Relationship> relationships(UUID eventId,UUID runId,String candidateId,int page,int pageSize){validPage(page,pageSize);requireCompleted(get(eventId,runId));if(candidateId==null||!candidateId.matches("multi-[a-f0-9]{64}"))throw invalid();int found=jdbc.queryForObject("select count(*) from td_multi_event_investigation_candidates where run_id=? and candidate_id=?",Integer.class,runId.toString(),candidateId);if(found!=1)throw notFound();List<Relationship> rows=jdbc.query("select id,signal_type,account_count,source_scope_count from td_multi_event_investigation_relationships where run_id=? and candidate_id=? order by signal_type,id limit ? offset ?",(rs,n)->{UUID id=uuid(rs.getString(1));List<String> memberHashes=jdbc.query("select account_reference_hmac from td_multi_event_investigation_relationship_members where relationship_id=? order by account_reference_hmac limit 21",(r,i)->r.getString(1),id.toString());boolean truncated=memberHashes.size()>20;if(truncated)memberHashes=memberHashes.subList(0,20);List<String> opaqueMembers=memberHashes.stream().map(account->CandidatePipelineSupport.sha256("MEI_MEMBER",runId.toString(),candidateId,account).substring(0,24)).toList();List<ScopeView> sourceScopes=jdbc.query("select s.event_id,s.performance_id,s.ledger_version_id,s.external_event_ref,s.source_batch_id from td_multi_event_investigation_relationship_sources rs join td_multi_event_investigation_scopes s on s.run_id=rs.run_id and s.performance_id=rs.performance_id where rs.relationship_id=? order by s.event_id,s.performance_id",(r,i)->new ScopeView(uuid(r.getString(1)),uuid(r.getString(2)),uuid(r.getString(3)),r.getString(4),r.getString(5)),id.toString());return new Relationship(id,rs.getString(2),rs.getInt(3),rs.getInt(4),opaqueMembers,truncated,sourceScopes);},runId.toString(),candidateId,pageSize+1,page*pageSize);return page(rows,page,pageSize);}
    public List<ScopeView> scopes(UUID eventId,UUID runId){requireCompleted(get(eventId,runId));return jdbc.query("select event_id,performance_id,ledger_version_id,external_event_ref,source_batch_id from td_multi_event_investigation_scopes where run_id=? order by event_id,performance_id",(rs,n)->new ScopeView(uuid(rs.getString(1)),uuid(rs.getString(2)),uuid(rs.getString(3)),rs.getString(4),rs.getString(5)),runId.toString());}
    public Accepted retry(UUID eventId,UUID runId){if(!enabled)throw incomplete("MULTI_EVENT_DISABLED");get(eventId,runId);
        // 퇴역 점수 버전으로 저장된 실행은 읽기 전용입니다.
        String storedVersion=jdbc.queryForObject("select score_version from td_multi_event_investigation_runs where id=?",String.class,runId.toString());
        if(!SCORE_VERSION.equals(storedVersion)) throw incomplete("SCORE_VERSION_RETIRED");int changed=jdbc.update("update td_multi_event_investigation_runs set status='PENDING',failure_code=null,updated_at=utc_timestamp(6),row_version=row_version+1 where id=? and status='RETRYABLE' and attempt_count<3 and lease_owner is null",runId.toString());if(changed!=1)throw incomplete("MULTI_EVENT_RUN_NOT_RETRYABLE");return new Accepted(runId,false,"PENDING");}

    private void authorizeAllRunEvents(CandidatePipelineAccess.Scope anchor,List<Run> runs){for(Run run:runs)authorizeRunEvents(anchor,run.id());}
    private void authorizeRunEvents(CandidatePipelineAccess.Scope anchor,UUID runId){
        List<UUID> eventIds=jdbc.query("select distinct event_id from td_multi_event_investigation_scopes where run_id=? order by event_id",(rs,n)->uuid(rs.getString(1)),runId.toString());
        if(eventIds.isEmpty()||!eventIds.contains(anchor.eventId()))throw notFound();
        for(UUID eventId:eventIds){
            CandidatePipelineAccess.Scope current=access.event(eventId,ROLES);
            if(!anchor.tenantId().equals(current.tenantId())||!anchor.membershipId().equals(current.membershipId()))throw notFound();
        }
    }

    List<Scope> scopesForWorker(UUID runId){return jdbc.query("select event_id,performance_id,ledger_version_id,external_event_ref,source_batch_id,(select supplier_namespace from td_multi_event_investigation_runs where id=s.run_id),policy_snapshot_id from td_multi_event_investigation_scopes s where run_id=? order by event_id,performance_id",(rs,n)->new Scope(uuid(rs.getString(1)),uuid(rs.getString(2)),uuid(rs.getString(3)),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7)==null?null:uuid(rs.getString(7))),runId.toString());}
    private List<Scope> heads(UUID tenant,UUID event,Set<UUID> requested){String base="select h.event_id,h.performance_id,h.version_id,e.external_event_ref,v.source_batch_id,v.source_system,(select ps.snapshot_id from td_bulk_ledger_track1_bulk_jobs pj join td_bulk_ledger_track1_policy_snapshots ps on ps.job_id=pj.id and ps.ledger_version_id=pj.ledger_version_id where pj.tenant_id=h.tenant_id and pj.event_id=h.event_id and pj.performance_id=h.performance_id and pj.ledger_version_id=h.version_id and pj.status='COMPLETED' and pj.purchase_limit_evaluations_status='COMPLETED' order by pj.completed_at desc,pj.id desc limit 1) from td_bulk_ledger_publication_heads h join td_bulk_ledger_versions v on v.id=h.version_id and v.status='PUBLISHED' join events e on e.id=h.event_id and e.tenant_id=h.tenant_id where h.tenant_id=? and h.event_id=?";if(requested.isEmpty())return jdbc.query(base+" order by h.performance_id limit 501",(rs,n)->new Scope(uuid(rs.getString(1)),uuid(rs.getString(2)),uuid(rs.getString(3)),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7)==null?null:uuid(rs.getString(7))),tenant.toString(),event.toString());String marks=String.join(",",java.util.Collections.nCopies(requested.size(),"?"));List<Object> args=new ArrayList<>(List.of(tenant.toString(),event.toString()));requested.stream().map(UUID::toString).sorted().forEach(args::add);args.add(requested.size()+1);return jdbc.query(base+" and h.performance_id in ("+marks+") order by h.performance_id limit ?",(rs,n)->new Scope(uuid(rs.getString(1)),uuid(rs.getString(2)),uuid(rs.getString(3)),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7)==null?null:uuid(rs.getString(7))),args.toArray());}
    private IdentityContract identity(List<Scope> scopes){
        String marks=String.join(",",java.util.Collections.nCopies(scopes.size(),"?"));List<Object> ids=scopes.stream().map(scope->(Object)scope.versionId().toString()).toList();
        List<VersionIdentity> rows=jdbc.query("select version_id,hmac_purpose,hmac_key_version from td_bulk_ledger_track1_ticket_signals where version_id in ("+marks+") group by version_id,hmac_purpose,hmac_key_version",(rs,n)->new VersionIdentity(uuid(rs.getString(1)),rs.getString(2),rs.getString(3)),ids.toArray());
        if(rows.size()!=scopes.size()||rows.stream().anyMatch(row->!"TRACK1_CONNECTION".equals(row.purpose()))) return null;
        Set<UUID> covered=rows.stream().map(VersionIdentity::versionId).collect(Collectors.toSet());Set<String> versions=rows.stream().map(VersionIdentity::keyVersion).collect(Collectors.toSet());
        return covered.size()==scopes.size()&&versions.size()==1?new IdentityContract("TRACK1_CONNECTION",versions.iterator().next()):null;
    }

    static String canonicalLedgerVersionRows(List<Scope> scopes){
        return scopes.stream().sorted(Comparator.comparing((Scope s)->s.eventId().toString())
                .thenComparing(s->s.performanceId().toString()))
                .map(s->s.eventId()+"|"+s.performanceId()+"|"+s.versionId())
                .reduce((a,b)->a+"\n"+b).orElseThrow();
    }
    private Claim claim(){
        List<Claim> rows=jdbc.query("""
            select id,tenant_id,fence_token,status,data_job_id,artifact_id,artifact_object_version,artifact_sha256,artifact_record_count,artifact_cancelled_ticket_count,attempt_count
            from td_multi_event_investigation_runs
            where (data_job_id is not null or attempt_count<3)
              and ((status in ('PENDING','DATA_PENDING','RETRYABLE') and lease_until is null)
                or (status='RUNNING' and lease_until<utc_timestamp(6)))
            order by created_at limit 1 for update skip locked
            """,(rs,n)->new Claim(uuid(rs.getString(1)),uuid(rs.getString(2)),rs.getLong(3)+1,rs.getString(4),
                    rs.getString(5)==null?null:uuid(rs.getString(5)),rs.getString(6),rs.getString(7),rs.getString(8),
                    nullableLong(rs,9),rs.getInt(10),rs.getInt(11)));
        if(rows.isEmpty())return null;
        Claim claim=rows.getFirst();
        int incrementAttempt=shouldIncrementAttempt(claim.priorStatus(),claim.dataJobId(),claim.artifactId())?1:0;
        int updated=jdbc.update("""
            update td_multi_event_investigation_runs set status='RUNNING',lease_owner=?,
              lease_until=date_add(utc_timestamp(6),interval 30 minute),fence_token=?,
              attempt_count=attempt_count+?,updated_at=utc_timestamp(6),row_version=row_version+1
            where id=? and fence_token=?
            """,owner(claim),claim.fence(),incrementAttempt,claim.id().toString(),claim.fence()-1);
        return updated==1?claim:null;
    }
    private void expireExhaustedLeases(){jdbc.update("update td_multi_event_investigation_runs set status='FAILED',failure_code='RETRY_LIMIT_EXCEEDED',lease_owner=null,lease_until=null,updated_at=utc_timestamp(6),row_version=row_version+1 where status='RUNNING' and data_job_id is null and attempt_count>=3 and lease_until<utc_timestamp(6)");}

    static boolean shouldIncrementAttempt(String priorStatus,UUID dataJobId,String artifactId){
        return dataJobId==null&&!("DATA_PENDING".equals(priorStatus)&&artifactId!=null);
    }

    /** Build and pin the ticket stream before asking Data to run the full multi-performance graph. */
    private void prepareArtifact(Claim claim) {
        if(storage==null) throw new Blocked("MULTI_EVENT_ARTIFACT_STORAGE_UNAVAILABLE");
        String stage="LOAD_SCOPES";
        List<Scope> scopes=scopesForWorker(claim.id());
        if(scopes.size()<2) throw new Blocked("FIXED_LEDGER_SCOPE_MISSING");
        stage="LOAD_RUN_INPUT";
        RunInput input=runInput(claim);
        Path path=null,quantityPath=null;
        try {
            path=Files.createTempFile("td-mei-", ".ndjson");
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            stage="WRITE_BASE_ARTIFACT";
            ArtifactWriteResult written=writeArtifactRows(claim,scopes,input,path,digest);
            long count=written.recordCount();
            if(count<1) throw new Blocked("NO_EFFECTIVE_TICKETS");
            long artifactBytes=Files.size(path);
            if(artifactBytes>artifactByteLimit()) throw new Blocked("MULTI_EVENT_ARTIFACT_TOO_LARGE");
            String sha=HexFormat.of().formatHex(digest.digest());
            String artifact="mei-"+claim.id().toString().replace("-","")+"-"+claim.fence();
            BulkLedgerUploadStorage.VerifiedObject stored;
            stage="PUT_BASE_ARTIFACT";
            try(InputStream in=Files.newInputStream(path)) {
                stored=storage.putImmutable(artifact,in,artifactBytes,sha,()->heartbeat(claim));
            }
            if(stored.versionId()==null||stored.versionId().isBlank()||stored.versionId().length()>255
                    ||stored.byteSize()!=Files.size(path)||!sha.equals(stored.sha256()))
                throw new Blocked("MULTI_EVENT_ARTIFACT_PROOF_INVALID");
            Exp3ArtifactStored quantityStored=null;
            // 사전등록대로 수량 증거 sidecar는 exp3 요청에만 붙인다. exp2 요청과 결과는 기존 계약 그대로 둔다.
            if(exp3QuantitySidecarApplies(exp3QuantityEvidenceEnabled,input.scoreVersion())){
                stage="WRITE_QUANTITY_SIDECAR";
                quantityPath=Files.createTempFile("td-mei-exp3-quantity-", ".ndjson");
                MessageDigest quantityDigest=MessageDigest.getInstance("SHA-256");
                long quantityCount=writeExp3QuantityEvidence(claim,scopes,input,quantityPath,quantityDigest);
                long quantityBytes=Files.size(quantityPath);
                if(quantityCount<scopes.size()||quantityCount>MAX_EXP3_QUANTITY_RECORDS)
                    throw new Blocked("EXP3_QUANTITY_RECORD_COUNT_INVALID");
                if(quantityBytes>artifactByteLimit()) throw new Blocked("EXP3_QUANTITY_ARTIFACT_TOO_LARGE");
                String quantitySha=HexFormat.of().formatHex(quantityDigest.digest());
                String quantityArtifact=artifact+"-exp3-quantity";
                BulkLedgerUploadStorage.VerifiedObject quantityObject;
                stage="PUT_QUANTITY_SIDECAR";
                try(InputStream in=Files.newInputStream(quantityPath)){
                    quantityObject=storage.putImmutable(quantityArtifact,in,quantityBytes,quantitySha,()->heartbeat(claim));
                }
                if(quantityObject.versionId()==null||quantityObject.versionId().isBlank()||quantityObject.versionId().length()>255
                        ||quantityObject.byteSize()!=quantityBytes||!quantitySha.equals(quantityObject.sha256()))
                    throw new Blocked("EXP3_QUANTITY_ARTIFACT_PROOF_INVALID");
                quantityStored=new Exp3ArtifactStored(quantityArtifact,quantityObject.versionId(),quantityObject.sha256(),quantityCount);
            }
            Exp3ArtifactStored finalQuantityStored=quantityStored;
            stage="PERSIST_ARTIFACT_METADATA";
            tx.executeWithoutResult(status->{
                requireLease(claim);
                int changed=jdbc.update("""
                    update td_multi_event_investigation_runs
                    set artifact_id=?,artifact_object_version=?,artifact_sha256=?,artifact_record_count=?,artifact_cancelled_ticket_count=?,
                        exp3_quantity_artifact_id=?,exp3_quantity_artifact_object_version=?,exp3_quantity_artifact_sha256=?,exp3_quantity_artifact_record_count=?,
                        status='DATA_PENDING',lease_owner=null,lease_until=null,failure_code=null,
                        updated_at=utc_timestamp(6),row_version=row_version+1
                    where id=? and status='RUNNING' and fence_token=? and lease_owner=?
                    """,artifact,stored.versionId(),stored.sha256(),count,written.cancelledTicketRecordCount(),
                    finalQuantityStored==null?null:finalQuantityStored.artifactId(),
                    finalQuantityStored==null?null:finalQuantityStored.objectVersion(),
                    finalQuantityStored==null?null:finalQuantityStored.sha256(),
                    finalQuantityStored==null?null:finalQuantityStored.recordCount(),
                    claim.id().toString(),claim.fence(),owner(claim));
                if(changed!=1) throw new Blocked("RUN_LEASE_LOST");
            });
        } catch(Blocked e){throw e;}
        catch(BulkLedgerUploadStorage.InvalidObject|BulkLedgerUploadStorage.ObjectChanged e){
            log.warn("Multi-event artifact preparation failed runId={} stage={} exceptionType={} errorCode={}",
                    claim.id(),stage,e.getClass().getSimpleName(),"MULTI_EVENT_ARTIFACT_INVALID");
            throw e;
        }
        catch(Exception e){
            Throwable root=e;
            while(root.getCause()!=null&&root.getCause()!=root)root=root.getCause();
            log.warn("Multi-event artifact preparation failed runId={} stage={} exceptionType={} errorCode={}",
                    claim.id(),stage,root.getClass().getSimpleName(),"MULTI_EVENT_ANALYSIS_FAILED");
            throw new RuntimeException("Multi-event artifact preparation failed",e);
        }
        finally {
            if(path!=null)try{Files.deleteIfExists(path);}catch(Exception ignored){}
            if(quantityPath!=null)try{Files.deleteIfExists(quantityPath);}catch(Exception ignored){}
        }
    }

    private ArtifactWriteResult writeArtifactRows(Claim claim,List<Scope> scopes,RunInput input,Path path,MessageDigest digest) throws Exception {
        long[] total={0},byteTotal={0};
        int[] cancelledTotal={0};
        try(var output=new BufferedOutputStream(Files.newOutputStream(path))) {
            for(Scope scope:scopes) {
                long[] ordinal={0};
                int queryLimit=(int)Math.min((long)MAX_ARTIFACT_TICKETS-total[0]+1,Integer.MAX_VALUE);
                jdbc.query(connection->{
                    PreparedStatement statement=connection.prepareStatement(ARTIFACT_TICKET_SQL,ResultSet.TYPE_FORWARD_ONLY,ResultSet.CONCUR_READ_ONLY);
                    statement.setFetchSize(MYSQL_STREAMING_FETCH_SIZE);
                    statement.setString(1,scope.versionId().toString());
                    statement.setString(2,scope.versionId().toString());
                    statement.setString(3,input.tenantId().toString());
                    statement.setString(4,scope.eventId().toString());
                    statement.setString(5,input.supplierNamespace());
                    statement.setTimestamp(6,java.sql.Timestamp.from(input.analysisAsOf().toInstant()));
                    statement.setTimestamp(7,java.sql.Timestamp.from(input.analysisAsOf().toInstant()));
                    statement.setString(8,scope.policySnapshotId()==null?null:scope.policySnapshotId().toString());
                    statement.setString(9,scope.versionId().toString());
                    statement.setString(10,scope.performanceId().toString());
                    statement.setTimestamp(11,java.sql.Timestamp.from(input.analysisStartAt().toInstant()));
                    statement.setTimestamp(12,java.sql.Timestamp.from(input.analysisEndAt().toInstant()));
                    statement.setInt(13,queryLimit);
                    return statement;
                },rs->{
                    try {
                        if(total[0]>=MAX_ARTIFACT_TICKETS) throw new Blocked("MULTI_EVENT_TICKET_LIMIT_EXCEEDED");
                        MultiEventAnalysisDto.Ticket ticket=ticketFromResultSet(rs,scope,input,++ordinal[0]);
                        byte[] bytes=(json.writeValueAsString(ticket)+"\n").getBytes(StandardCharsets.UTF_8);
                        if(bytes.length>artifactByteLimit()-byteTotal[0]) throw new Blocked("MULTI_EVENT_ARTIFACT_TOO_LARGE");
                        output.write(bytes); digest.update(bytes); total[0]++;
                        byteTotal[0]+=bytes.length;
                    if(total[0]%10_000==0) heartbeat(claim);
                    } catch(Blocked e){throw e;} catch(Exception e){throw new RuntimeException(e);}
                });
                if(cancelledTicketTransferEnabled) {
                    int cancellationLimit=(int)Math.min((long)MAX_ARTIFACT_TICKETS-total[0]+1,Integer.MAX_VALUE);
                    jdbc.query(connection->{
                        PreparedStatement statement=connection.prepareStatement(ARTIFACT_CANCELLED_TICKET_SQL,
                                ResultSet.TYPE_FORWARD_ONLY,ResultSet.CONCUR_READ_ONLY);
                        statement.setFetchSize(MYSQL_STREAMING_FETCH_SIZE);
                        statement.setString(1,scope.versionId().toString());
                        statement.setTimestamp(2,java.sql.Timestamp.from(input.analysisStartAt().toInstant()));
                        statement.setTimestamp(3,java.sql.Timestamp.from(input.analysisEndAt().toInstant()));
                        statement.setString(4,input.keyVersion());
                        statement.setInt(5,cancellationLimit);
                        return statement;
                    },rs->{
                        try {
                            if(total[0]>=MAX_ARTIFACT_TICKETS) throw new Blocked("MULTI_EVENT_TICKET_LIMIT_EXCEEDED");
                            MultiEventAnalysisDto.CancelledTicket cancelled=cancelledTicketFromResultSet(rs,scope,input,++ordinal[0]);
                            byte[] bytes=(json.writeValueAsString(new MultiEventAnalysisDto.ArtifactCancelledTicketRecord(
                                    "CANCELLED_TICKET",cancelled))+"\n").getBytes(StandardCharsets.UTF_8);
                            if(bytes.length>artifactByteLimit()-byteTotal[0]) throw new Blocked("MULTI_EVENT_ARTIFACT_TOO_LARGE");
                            output.write(bytes); digest.update(bytes); total[0]++; cancelledTotal[0]++;
                            byteTotal[0]+=bytes.length;
                            if(total[0]%10_000==0) heartbeat(claim);
                        } catch(Blocked e){throw e;} catch(Exception e){throw new RuntimeException(e);}
                    });
                }
            }
        }
        return new ArtifactWriteResult(total[0],cancelledTotal[0]);
    }

    /** Writes exp3-only quantity aggregates and E1 event inputs beside the unchanged exp2 artifact. */
    private long writeExp3QuantityEvidence(Claim claim,List<Scope> scopes,RunInput input,Path path,MessageDigest digest) throws Exception {
        long[] total={0},byteTotal={0},activeSourceRows={0},reservationEventRows={0},cancellationEventRows={0};
        try(var output=new BufferedOutputStream(Files.newOutputStream(path))) {
            for(Scope scope:scopes) {
                Exp3ScopeMetadata metadata=exp3ScopeMetadata(scope);
                Exp3SourceVersionSummary sourceVersions=exp3SourceVersions(scope,input);
                String sourceVersionCandidate=sourceVersions.distinctCount()==0?metadata.policySourceVersion():sourceVersions.firstSourceVersion();
                String sourceVersion=exp3ShortText(sourceVersionCandidate);
                String policySourceVersion=exp3ShortText(metadata.policySourceVersion());
                boolean sourceVersionMatches=sourceVersion!=null&&sourceVersions.distinctCount()<=1&&sourceVersions.missingSourceCount()==0
                        &&(policySourceVersion==null||sourceVersions.distinctCount()==0
                        ||policySourceVersion.equals(sourceVersions.firstSourceVersion()));
                OffsetDateTime sourceAsOf=metadata.policySourceAsOf()!=null?metadata.policySourceAsOf():metadata.ledgerSourceAsOf();
                boolean sourceAsOfMatches=metadata.policySourceAsOf()==null||metadata.ledgerSourceAsOf()==null
                        ||metadata.policySourceAsOf().equals(metadata.ledgerSourceAsOf());
                boolean sourceProvenanceUsable=sourceVersionMatches&&sourceVersion!=null&&sourceAsOf!=null
                        &&sourceAsOfMatches&&!input.analysisEndAt().isAfter(sourceAsOf);
                long[] quantities=new long[7];
                if(sourceProvenanceUsable) scanExp3QuantityRows(scope,input,quantities);
                activeSourceRows[0]+=quantities[1];
                if(activeSourceRows[0]>MAX_ARTIFACT_TICKETS) throw new Blocked("EXP3_QUANTITY_SCOPE_LIMIT_EXCEEDED");
                String quantityDataStatus=metadata.quantityDataStatus()==null?"UNKNOWN":metadata.quantityDataStatus();
                if(!sourceVersionMatches||!sourceAsOfMatches||(sourceAsOf==null&&!"UNKNOWN".equals(quantityDataStatus))
                        ||(sourceAsOf!=null&&input.analysisEndAt().isAfter(sourceAsOf))||quantities[6]>0)
                    quantityDataStatus="INCOMPLETE";
                if(!Set.of("COMPLETE","INCOMPLETE","UNKNOWN").contains(quantityDataStatus)) quantityDataStatus="UNKNOWN";

                int reservationCount=0,cancellationCount=0;
                long invalidEventCount=0,missingReservationTimeCount=0;
                if(sourceProvenanceUsable){
                    Exp3EventCount reservations=countExp3Events(scope,input,sourceVersion,true);
                    Exp3EventCount cancellations=countExp3Events(scope,input,sourceVersion,false);
                    reservationCount=reservations.validCount(); cancellationCount=cancellations.validCount();
                    invalidEventCount=reservations.invalidCount()+cancellations.invalidCount();
                    missingReservationTimeCount=reservations.missingTimeCount();
                    reservationEventRows[0]+=reservations.totalCount();
                    cancellationEventRows[0]+=cancellations.totalCount();
                    if(reservationEventRows[0]>MAX_ARTIFACT_TICKETS||cancellationEventRows[0]>MAX_ARTIFACT_TICKETS)
                        throw new Blocked("EXP3_REBOOKING_EVENT_COUNT_EXCEEDED");
                }
                String rebookingStatus=sourceVersion==null||sourceAsOf==null?"UNKNOWN"
                        :(!sourceProvenanceUsable||invalidEventCount>0||missingReservationTimeCount>0?"INCOMPLETE":"COMPLETE");

                String policyStatus=normalizeExp3PolicyStatus(metadata.policyVerificationStatus());
                boolean policyProvenanceComplete=sourceVersion!=null&&sourceAsOf!=null
                        &&sourceVersion.equals(policySourceVersion)&&metadata.policySnapshotId()!=null
                        &&exp3ShortText(metadata.policyVersion())!=null
                        &&metadata.confirmedPurchaseLimit()!=null
                        &&metadata.confirmedPurchaseLimit()>=1&&metadata.confirmedPurchaseLimit()<=100
                        &&!input.analysisEndAt().isAfter(sourceAsOf)&&sourceAsOfMatches;
                if("CONFIRMED".equals(policyStatus)&&!policyProvenanceComplete) policyStatus="NOT_CONFIRMED";
                Integer confirmedLimit="CONFIRMED".equals(policyStatus)?metadata.confirmedPurchaseLimit():null;
                String quantityPolicyVersion="CONFIRMED".equals(policyStatus)?metadata.policyVersion():null;

                int expectedAccounts=(int)quantities[0];
                int expectedRows=(int)quantities[1];
                int expectedTicketRows=(int)quantities[2];
                int expectedOrderRows=(int)quantities[3];
                long expectedOrderQuantity=quantities[4],expectedActualQuantity=quantities[5];
                if(total[0]>=MAX_EXP3_QUANTITY_RECORDS) throw new Blocked("EXP3_QUANTITY_RECORD_COUNT_INVALID");
                var scopeManifest=new MultiEventAnalysisDto.Exp3QuantityScopeManifestRecord(
                        "EXP3_QUANTITY_SCOPE_MANIFEST","exp3-quantity-evidence-v1",claim.id(),claim.tenantId(),
                        input.supplierNamespace(),scope.externalEventRef(),scope.performanceId(),scope.versionId(),
                        input.purpose(),input.keyVersion(),sourceVersion,sourceAsOf,input.analysisStartAt(),input.analysisEndAt(),
                        metadata.ledgerCompleteSnapshot(),quantityDataStatus,
                        normalizeCancellationHandling(metadata.cancellationHandling()),
                        normalizeDuplicateHandling(metadata.duplicateHandling()),
                        "LATEST_REVISION_PER_TICKET_REFERENCE", "DEDUPLICATED".equals(metadata.duplicateHandling()),
                        policyStatus,metadata.policySnapshotId(),quantityPolicyVersion,
                        policySourceVersion,confirmedLimit,expectedAccounts,expectedRows,expectedTicketRows,
                        expectedOrderRows,expectedOrderQuantity,expectedActualQuantity,rebookingStatus,
                        reservationCount,cancellationCount);
                byteTotal[0]+=writeExp3Record(output,digest,scopeManifest,byteTotal[0]); total[0]++;
                if(total[0]>MAX_EXP3_QUANTITY_RECORDS||byteTotal[0]>artifactByteLimit())
                    throw new Blocked("EXP3_QUANTITY_ARTIFACT_TOO_LARGE");

                if(sourceProvenanceUsable) writeExp3QuantityAccountRows(claim,scope,input,sourceVersion,sourceAsOf,
                        output,digest,total,byteTotal);
                if(sourceProvenanceUsable) {
                    writeExp3RebookingEvents(claim,scope,input,sourceVersion,sourceAsOf,true,output,digest,total,byteTotal);
                    writeExp3RebookingEvents(claim,scope,input,sourceVersion,sourceAsOf,false,output,digest,total,byteTotal);
                }
                heartbeat(claim);
            }
        }
        return total[0];
    }

    private Exp3ScopeMetadata exp3ScopeMetadata(Scope scope) {
        return jdbc.queryForObject("""
                select v.source_as_of,ps.source_as_of,ps.source_version,ps.ledger_complete_snapshot,
                       ps.policy_verification_status,ps.quantity_data_status,ps.cancellation_handling,
                       ps.duplicate_handling,ps.snapshot_id,ps.policy_version,ps.max_tickets_per_account
                from td_bulk_ledger_versions v
                left join td_bulk_ledger_track1_policy_snapshots ps
                  on ps.snapshot_id=? and ps.ledger_version_id=v.id
                where v.id=?
                """,(rs,n)->new Exp3ScopeMetadata(nullableTime(rs,1),nullableTime(rs,2),rs.getString(3),
                rs.getBoolean(4)&&!rs.wasNull(),rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),
                rs.getString(9)==null?null:uuid(rs.getString(9)),rs.getString(10),(Integer)rs.getObject(11)),
                scope.policySnapshotId()==null?null:scope.policySnapshotId().toString(),scope.versionId().toString());
    }

    private Exp3SourceVersionSummary exp3SourceVersions(Scope scope,RunInput input) {
        return jdbc.queryForObject("""
                with recursive l as (
                  select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
                  union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p
                    join l on l.base_version_id=p.id where p.status='PUBLISHED' and p.generation_no=l.generation_no
                    and p.revision_no=l.revision_no-1
                ), ranked as (
                  select tv.source_version,tv.ticket_status,tv.purchased_at,tv.reserved_at,tv.cancelled_at,
                         row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn
                  from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id
                )
                select count(distinct source_version),min(source_version),
                       coalesce(sum(case when source_version is null then 1 else 0 end),0)
                from ranked
                where rn=1 and ((ticket_status='ACTIVE' and ((purchased_at>=? and purchased_at<?)
                  or (reserved_at>=? and reserved_at<?)))
                  or (ticket_status in ('CANCELLED','REFUNDED') and cancelled_at>=? and cancelled_at<?))
                """,(rs,n)->new Exp3SourceVersionSummary(rs.getInt(1),rs.getString(2),rs.getLong(3)),scope.versionId().toString(),
                Timestamp.from(input.analysisStartAt().toInstant()),Timestamp.from(input.analysisEndAt().toInstant()),
                Timestamp.from(input.analysisStartAt().toInstant()),Timestamp.from(input.analysisEndAt().toInstant()),
                Timestamp.from(input.analysisStartAt().toInstant()),Timestamp.from(input.analysisEndAt().toInstant()));
    }

    private void scanExp3QuantityRows(Scope scope,RunInput input,long[] totals) {
        jdbc.query(connection->{
            PreparedStatement statement=connection.prepareStatement(EXP3_ACCOUNT_QUANTITY_ROWS_SQL,
                    ResultSet.TYPE_FORWARD_ONLY,ResultSet.CONCUR_READ_ONLY);
            statement.setFetchSize(MYSQL_STREAMING_FETCH_SIZE);
            statement.setString(1,scope.versionId().toString()); statement.setString(2,input.keyVersion());
            statement.setTimestamp(3,Timestamp.from(input.analysisStartAt().toInstant()));
            statement.setTimestamp(4,Timestamp.from(input.analysisEndAt().toInstant()));
            return statement;
        },rs->{
            String account=rs.getString(1); long badKeyRows=rs.getLong(7);
            if(account==null||!account.matches("[0-9a-f]{64}")||badKeyRows>0){totals[6]++;return;}
            int ticketRows=rs.getInt(2),orderRows=rs.getInt(3),activeRows=rs.getInt(5);
            long orderQuantity=rs.getLong(4),actual=rs.getLong(6);
            if(activeRows<1||activeRows>MAX_ARTIFACT_TICKETS||ticketRows+orderRows!=activeRows
                    ||actual<1||actual>40_000_000L||orderQuantity>40_000_000L)
                throw new Blocked("EXP3_QUANTITY_SOURCE_ROW_INVALID");
            totals[0]++; totals[1]+=activeRows; totals[2]+=ticketRows; totals[3]+=orderRows;
            totals[4]+=orderQuantity; totals[5]+=actual;
            if(totals[1]>MAX_ARTIFACT_TICKETS||totals[4]>40_000_000L||totals[5]>40_000_000L)
                throw new Blocked("EXP3_QUANTITY_SCOPE_LIMIT_EXCEEDED");
        });
    }

    private void writeExp3QuantityAccountRows(Claim claim,Scope scope,RunInput input,String sourceVersion,
            OffsetDateTime sourceAsOf,BufferedOutputStream output,MessageDigest digest,long[] total,long[] byteTotal) {
        jdbc.query(connection->{
            PreparedStatement statement=connection.prepareStatement(EXP3_ACCOUNT_QUANTITY_ROWS_SQL,
                    ResultSet.TYPE_FORWARD_ONLY,ResultSet.CONCUR_READ_ONLY);
            statement.setFetchSize(MYSQL_STREAMING_FETCH_SIZE);
            statement.setString(1,scope.versionId().toString()); statement.setString(2,input.keyVersion());
            statement.setTimestamp(3,Timestamp.from(input.analysisStartAt().toInstant()));
            statement.setTimestamp(4,Timestamp.from(input.analysisEndAt().toInstant()));
            return statement;
        },rs->{
            try {
                String account=rs.getString(1); if(account==null||!account.matches("[0-9a-f]{64}")||rs.getLong(7)>0)return;
                var evidence=new MultiEventAnalysisDto.Exp3AccountQuantityEvidenceRecord(
                        "EXP3_ACCOUNT_QUANTITY_EVIDENCE","exp3-quantity-evidence-v1",claim.id(),claim.tenantId(),
                        input.supplierNamespace(),scope.externalEventRef(),scope.performanceId(),scope.versionId(),
                        input.purpose(),input.keyVersion(),account,sourceVersion,sourceAsOf,input.analysisStartAt(),input.analysisEndAt(),
                        rs.getInt(5),rs.getInt(2),rs.getInt(3),rs.getLong(4),rs.getLong(6));
                byteTotal[0]+=writeExp3Record(output,digest,evidence,byteTotal[0]); total[0]++;
                checkExp3SidecarBounds(total[0],byteTotal[0]);
            } catch(Blocked e){throw e;} catch(Exception e){throw new RuntimeException(e);}
        });
    }

    private Exp3EventCount countExp3Events(Scope scope,RunInput input,String sourceVersion,boolean reservation) {
        String tableStatus=reservation?"r.ticket_status='ACTIVE' and ((r.reserved_at>=? and r.reserved_at<?)"
                +" or (r.reserved_at is null and r.purchased_at>=? and r.purchased_at<?))"
                :"r.ticket_status in ('CANCELLED','REFUNDED') and r.cancelled_at>=? and r.cancelled_at<?";
        String missingTimeCount=reservation?"coalesce(sum(case when r.reserved_at is null then 1 else 0 end),0)":"0";
        String sql="""
                with recursive l as (
                  select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
                  union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p
                    join l on l.base_version_id=p.id where p.status='PUBLISHED' and p.generation_no=l.generation_no
                    and p.revision_no=l.revision_no-1
                ), ranked as (
                  select tv.*,row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn
                  from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id
                )
                select count(*),coalesce(sum(case when r.account_reference_hmac regexp '^[0-9a-f]{64}$'
                    and r.ticket_reference_hmac regexp '^[0-9a-f]{64}$' and r.hmac_key_version=? and r.source_version=?
                    then 1 else 0 end),0),%s
                from ranked r where r.rn=1 and %s
                """.formatted(missingTimeCount,tableStatus);
        Integer[] counts=reservation?jdbc.queryForObject(sql,(rs,n)->new Integer[]{rs.getInt(1),rs.getInt(2),rs.getInt(3)},
                scope.versionId().toString(),input.keyVersion(),sourceVersion,
                Timestamp.from(input.analysisStartAt().toInstant()),Timestamp.from(input.analysisEndAt().toInstant()),
                Timestamp.from(input.analysisStartAt().toInstant()),Timestamp.from(input.analysisEndAt().toInstant()))
                :jdbc.queryForObject(sql,(rs,n)->new Integer[]{rs.getInt(1),rs.getInt(2),rs.getInt(3)},
                scope.versionId().toString(),input.keyVersion(),sourceVersion,
                Timestamp.from(input.analysisStartAt().toInstant()),Timestamp.from(input.analysisEndAt().toInstant()));
        return new Exp3EventCount(counts[0],counts[1],counts[0]-counts[1],counts[2]);
    }

    private void writeExp3RebookingEvents(Claim claim,Scope scope,RunInput input,String sourceVersion,
            OffsetDateTime sourceAsOf,boolean reservation,BufferedOutputStream output,MessageDigest digest,
            long[] total,long[] byteTotal) {
        String selectedFields=reservation
                ?"'RESERVATION' event_type,r.account_reference_hmac,r.ticket_reference_hmac,r.source_version,r.reserved_at event_at,r.seat_zone,r.seat_row,r.seat_number"
                :"r.ticket_status event_type,r.account_reference_hmac,r.ticket_reference_hmac,r.source_version,r.cancelled_at event_at,r.seat_zone,r.seat_row,r.seat_number";
        String filter=reservation
                ?"r.ticket_status='ACTIVE' and ((r.reserved_at>=? and r.reserved_at<?)"
                    +" or (r.reserved_at is null and r.purchased_at>=? and r.purchased_at<?))"
                :"r.ticket_status in ('CANCELLED','REFUNDED') and r.cancelled_at>=? and r.cancelled_at<?";
        String sql="""
                with recursive l as (
                  select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
                  union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p
                    join l on l.base_version_id=p.id where p.status='PUBLISHED' and p.generation_no=l.generation_no
                    and p.revision_no=l.revision_no-1
                ), ranked as (
                  select tv.*,row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn
                  from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id
                )
                select %s from ranked r where r.rn=1 and %s
                  and r.account_reference_hmac regexp '^[0-9a-f]{64}$'
                  and r.ticket_reference_hmac regexp '^[0-9a-f]{64}$'
                  and r.hmac_key_version=? and r.source_version=?
                order by r.ticket_reference_hmac
                """.formatted(selectedFields,filter);
        jdbc.query(connection->{
            PreparedStatement statement=connection.prepareStatement(sql,ResultSet.TYPE_FORWARD_ONLY,ResultSet.CONCUR_READ_ONLY);
            statement.setFetchSize(MYSQL_STREAMING_FETCH_SIZE);
            statement.setString(1,scope.versionId().toString());
            statement.setTimestamp(2,Timestamp.from(input.analysisStartAt().toInstant()));
            statement.setTimestamp(3,Timestamp.from(input.analysisEndAt().toInstant()));
            if(reservation){
                statement.setTimestamp(4,Timestamp.from(input.analysisStartAt().toInstant()));
                statement.setTimestamp(5,Timestamp.from(input.analysisEndAt().toInstant()));
                statement.setString(6,input.keyVersion()); statement.setString(7,sourceVersion);
            } else {
                statement.setString(4,input.keyVersion()); statement.setString(5,sourceVersion);
            }
            return statement;
        },rs->{
            try {
                String eventType=rs.getString(1);
                LocalDateTime eventAt=rs.getObject(5,LocalDateTime.class);
                var event=new MultiEventAnalysisDto.Exp3RebookingEventRecord(
                        "EXP3_REBOOKING_EVENT","exp3-quantity-evidence-v1",claim.id(),claim.tenantId(),
                        input.supplierNamespace(),scope.externalEventRef(),scope.performanceId(),scope.versionId(),
                        input.purpose(),input.keyVersion(),rs.getString(2),rs.getString(3),rs.getString(4),sourceAsOf,
                        input.analysisStartAt(),input.analysisEndAt(),eventType,
                        eventAt==null?null:eventAt.atOffset(ZoneOffset.UTC),
                        rs.getString(6),rs.getString(7),rs.getString(8));
                byteTotal[0]+=writeExp3Record(output,digest,event,byteTotal[0]); total[0]++;
                checkExp3SidecarBounds(total[0],byteTotal[0]);
            } catch(Blocked e){throw e;} catch(Exception e){throw new RuntimeException(e);}
        });
    }

    private long writeExp3Record(BufferedOutputStream output,MessageDigest digest,Object record,long currentBytes) throws Exception {
        byte[] bytes=(json.writeValueAsString(record)+"\n").getBytes(StandardCharsets.UTF_8);
        if(bytes.length>1_048_576||bytes.length>artifactByteLimit()-currentBytes)
            throw new Blocked("EXP3_QUANTITY_ARTIFACT_TOO_LARGE");
        output.write(bytes); digest.update(bytes); return bytes.length;
    }

    private void checkExp3SidecarBounds(long records,long bytes) {
        if(records>MAX_EXP3_QUANTITY_RECORDS) throw new Blocked("EXP3_QUANTITY_RECORD_COUNT_INVALID");
        if(bytes>artifactByteLimit()) throw new Blocked("EXP3_QUANTITY_ARTIFACT_TOO_LARGE");
    }

    private static String normalizeExp3PolicyStatus(String value) {
        if("CONFIRMED".equals(value)) return "CONFIRMED";
        if("NOT_CONFIRMED".equals(value)||"POLICY_NOT_CONFIRMED".equals(value)) return "NOT_CONFIRMED";
        return "UNKNOWN";
    }

    static String normalizeCancellationHandling(String value) {
        if("NETTED".equals(value)||"GROSS".equals(value)||"UNKNOWN".equals(value)) return value;
        return "UNKNOWN";
    }

    static String normalizeDuplicateHandling(String value) {
        if("DEDUPLICATED".equals(value)||"INCOMPLETE".equals(value)||"UNKNOWN".equals(value)) return value;
        return "UNKNOWN";
    }

    private static String exp3ShortText(String value) {
        return value!=null&&!value.isBlank()&&value.length()<=128?value:null;
    }

    private static final String ARTIFACT_TICKET_SQL="""
        with recursive l as (select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
          union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p join l on l.base_version_id=p.id where p.status='PUBLISHED' and p.generation_no=l.generation_no and p.revision_no=l.revision_no-1),
        ranked as (select tv.*,row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id)
        select r.reservation_reference_hmac,r.account_reference_hmac,r.purchased_at,r.hmac_key_version,r.source_version,
               s.payment_hmac,s.address_hmac,s.device_hmac,s.ip_hmac,s.refund_account_hmac,s.phone_hmac,s.ip_network_type,s.hmac_purpose,s.hmac_key_version,s.source_version,
               ps.snapshot_id,ps.source_version,ps.ledger_complete_snapshot,ps.policy_verification_status,ps.quantity_data_status,ps.data_completeness_reason,ps.cancellation_handling,ps.duplicate_handling,ps.max_tickets_per_account,
               lf.effective_ticket_quantity,lf.max_tickets_per_account,lf.policy_version,
               r.seat_zone,r.seat_row,r.seat_number,r.reserved_at,r.paid_at,r.account_created_at,s.device_observed_at,
               s.refund_account_observed_at,rp.id,rp.policy_version,rp.retention_days,rp.effective_from,rp.effective_until,rp.approved_at
        from ranked r left join td_bulk_ledger_track1_ticket_signals s on s.version_id=? and s.ticket_reference_hmac=r.ticket_reference_hmac
        left join td_exp3_resource_retention_policies rp on s.refund_account_hmac is not null and s.refund_account_observed_at is not null
          and rp.tenant_id=? and rp.event_id=? and rp.supplier_namespace=?
          and rp.resource_type='refund_account_hash' and rp.effective_from<=? and (rp.effective_until is null or rp.effective_until>?)
        left join td_bulk_ledger_track1_policy_snapshots ps on ps.snapshot_id=? and ps.ledger_version_id=?
        left join td_bulk_ledger_track1_bulk_limit_findings lf on lf.job_id=ps.job_id and lf.performance_id=? and lf.account_reference_hmac=r.account_reference_hmac
        where r.rn=1 and r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<?
        order by r.ticket_reference_hmac limit ?
        """;

    private static final String ARTIFACT_CANCELLED_TICKET_SQL="""
        with recursive l as (select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
          union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p join l on l.base_version_id=p.id where p.status='PUBLISHED' and p.generation_no=l.generation_no and p.revision_no=l.revision_no-1),
        ranked as (select tv.*,row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id)
        select r.ticket_reference_hmac,r.account_reference_hmac,r.hmac_key_version,r.source_version,
               r.seat_zone,r.seat_row,r.seat_number,r.cancelled_at
        from ranked r
        where r.rn=1 and r.ticket_status in ('CANCELLED','REFUNDED') and r.cancelled_at is not null
          and r.cancelled_at>=? and r.cancelled_at<? and r.hmac_key_version=?
        order by r.ticket_reference_hmac limit ?
        """;

    private static final String EXP3_ACCOUNT_QUANTITY_ROWS_SQL="""
        with recursive l as (
          select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
          union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p
            join l on l.base_version_id=p.id where p.status='PUBLISHED' and p.generation_no=l.generation_no
            and p.revision_no=l.revision_no-1
        ), ranked as (
          select tv.*,row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn
          from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id
        )
        select r.account_reference_hmac,
               sum(case when r.quantity_unit='TICKET' then 1 else 0 end),
               sum(case when r.quantity_unit='ORDER_LINE' then 1 else 0 end),
               sum(case when r.quantity_unit='ORDER_LINE' then r.ticket_quantity else 0 end),
               count(*),
               sum(case when r.quantity_unit='TICKET' then 1 else r.ticket_quantity end),
               sum(case when r.hmac_key_version=? then 0 else 1 end)
        from ranked r where r.rn=1 and r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<?
        group by r.account_reference_hmac order by r.account_reference_hmac
        """;

    private MultiEventAnalysisDto.CancelledTicket cancelledTicketFromResultSet(ResultSet rs,Scope scope,
            RunInput input,long ordinal) throws SQLException {
        String ticketHmac=rs.getString(1),accountHmac=rs.getString(2),keyVersion=rs.getString(3),sourceVersion=rs.getString(4);
        LocalDateTime cancelledAt=rs.getObject(8,LocalDateTime.class);
        if(ordinal<1||ordinal>MAX_ARTIFACT_TICKETS||ticketHmac==null||!ticketHmac.matches("[0-9a-f]{64}")
                ||accountHmac==null||!accountHmac.matches("[0-9a-f]{64}")||!input.keyVersion().equals(keyVersion)
                ||sourceVersion==null||sourceVersion.isBlank()||cancelledAt==null)
            throw new Blocked("CANCELLED_TICKET_IDENTITY_INVALID");
        return new MultiEventAnalysisDto.CancelledTicket(accountHmac,ticketHmac,scope.externalEventRef(),
                scope.performanceId(),scope.versionId(),input.supplierNamespace(),input.purpose(),keyVersion,sourceVersion,
                ordinal,rs.getString(5),rs.getString(6),rs.getString(7),cancelledAt.atOffset(ZoneOffset.UTC));
    }

    private MultiEventAnalysisDto.Ticket ticketFromResultSet(ResultSet rs,Scope scope,RunInput input,long ordinal) throws Exception {
        String rowKey=rs.getString(4),rowSource=rs.getString(5),purpose=rs.getString(13),key=rs.getString(14),signalSource=rs.getString(15);
        String account=rs.getString(2),reservation=rs.getString(1);
        if(ordinal<1||ordinal>MAX_ARTIFACT_TICKETS||!input.keyVersion().equals(rowKey)||!input.keyVersion().equals(key)
                ||!"TRACK1_CONNECTION".equals(purpose)||rowSource==null||!rowSource.equals(signalSource)
                ||account==null||reservation==null||!account.matches("[0-9a-f]{64}")||!reservation.matches("[0-9a-f]{64}")
                ||(rs.getString(6)==null&&rs.getString(7)==null&&rs.getString(8)==null&&rs.getString(9)==null&&rs.getString(10)==null&&rs.getString(11)==null))
            throw new Blocked("MULTI_EVENT_SIGNAL_OR_IDENTITY_INVALID");
        String quantityStatus="POLICY_NOT_CONFIRMED",quantityReason="POLICY_SNAPSHOT_UNAVAILABLE";
        Integer quantity=null,confirmedLimit=null; UUID quantitySnapshot=null; String policyVersion=null,quantitySourceVersion=null;
        String snapshotId=rs.getString(16),policySourceVersion=rs.getString(17),policyStatus=rs.getString(19),quantityDataStatus=rs.getString(20),cancellationHandling=rs.getString(22),duplicateHandling=rs.getString(23),snapshotPolicyVersion=rs.getString(27);
        long effectiveQuantity=rs.getLong(25);boolean quantityFound=!rs.wasNull();int policyLimit=rs.getInt(24);boolean policyLimitFound=!rs.wasNull();int findingLimit=rs.getInt(26);boolean findingLimitFound=!rs.wasNull();
        if(snapshotId!=null){
            quantitySnapshot=uuid(snapshotId);quantitySourceVersion=policySourceVersion;policyVersion=snapshotPolicyVersion;
            if(!"CONFIRMED".equals(policyStatus)) quantityReason="POLICY_NOT_CONFIRMED";
            else if(!"COMPLETE".equals(quantityDataStatus)||!rs.getBoolean(18)||"GROSS".equals(cancellationHandling)||!"DEDUPLICATED".equals(duplicateHandling)) {quantityStatus="INCOMPLETE";quantityReason=rs.getString(21)==null?"POLICY_QUANTITY_SOURCE_INCOMPLETE":rs.getString(21);}
            else if(policySourceVersion==null||!policySourceVersion.equals(rowSource)||!quantityFound||!policyLimitFound||!findingLimitFound||policyLimit!=findingLimit||snapshotPolicyVersion==null||!snapshotPolicyVersion.equals(rs.getString(27))||effectiveQuantity<1||effectiveQuantity>100||policyLimit<1||policyLimit>100) {quantityStatus="INCOMPLETE";quantityReason="POLICY_QUANTITY_SOURCE_MISMATCH";}
            else {quantityStatus="COMPLETE";quantityReason="POLICY_SNAPSHOT_AND_QUANTITY_VERIFIED";quantity=(int)effectiveQuantity;confirmedLimit=policyLimit;}
        }
        LocalDateTime purchased=rs.getObject(3,LocalDateTime.class);
        return new MultiEventAnalysisDto.Ticket(account,reservation,scope.externalEventRef(),scope.performanceId(),scope.versionId(),ordinal,
                input.supplierNamespace(),purpose,key,purchased==null?null:purchased.atOffset(ZoneOffset.UTC),quantity,confirmedLimit,
                quantitySnapshot,policyVersion,quantitySourceVersion,rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),
                rs.getString(11),rs.getString(12),quantityStatus,quantityReason,rowSource,
                rs.getString(28),rs.getString(29),rs.getString(30),nullableTime(rs,31),nullableTime(rs,32),nullableTime(rs,33),nullableTime(rs,34),
                nullableTime(rs,35),rs.getString(36)==null?null:uuid(rs.getString(36)),rs.getString(37),nullableInteger(rs,38),
                nullableTime(rs,39),nullableTime(rs,40),nullableTime(rs,41));
    }

    private void registerArtifact(Claim claim) {
        if(claim.artifactId()==null||claim.objectVersion()==null||claim.artifactSha256()==null||claim.artifactRecordCount()==null)
            throw new Blocked("MULTI_EVENT_ARTIFACT_METADATA_MISSING");
        List<Scope> scopes=scopesForWorker(claim.id());
        RunInput input=runInput(claim);
        Exp3ArtifactStored quantityStored=exp3ArtifactStored(claim.id());
        String inputFormat=quantityStored!=null?"multi-event-exp3-evidence-ndjson-v1"
                :claim.artifactCancelledTicketCount()>0?"multi-event-exp2-ndjson-v2":"multi-event-exp2-ndjson-v1";
        MultiEventAnalysisDto.Exp3QuantityEvidenceArtifact quantityReference=quantityStored==null?null
                :new MultiEventAnalysisDto.Exp3QuantityEvidenceArtifact("exp3-quantity-evidence-v1",
                        quantityStored.artifactId(),quantityStored.artifactId(),quantityStored.objectVersion(),
                        quantityStored.sha256(),quantityStored.recordCount());
        var manifest=new MultiEventAnalysisDto.ArtifactManifest(claim.artifactId(),claim.artifactId(),claim.objectVersion(),claim.artifactSha256(),
                claim.artifactRecordCount(),claim.artifactCancelledTicketCount(),inputFormat,claim.id(),claim.tenantId(),input.supplierNamespace(),input.purpose(),
                input.keyVersion(),input.ledgerDigest(),input.analysisAsOf(),input.analysisStartAt(),input.analysisEndAt(),input.scoreVersion(),input.projectionVersion(),
                scopes.stream().sorted(Comparator.comparing((Scope s)->s.eventId().toString()).thenComparing(s->s.performanceId().toString())).map(s->
                        new MultiEventAnalysisDto.ArtifactLedgerScope(s.externalEventRef(),s.eventId(),s.performanceId(),s.versionId(),s.sourceBatchId(),s.policySnapshotId())).toList(),
                quantityReference,exp3StageOf(input.projectionVersion()));
        var accepted=data.createMultiEventJob(new MultiEventAnalysisDto.ArtifactCreate(manifest),dataJobIdempotencyKey(claim.id()));
        if(accepted==null||accepted.jobId()==null||!Set.of("QUEUED","RUNNING","COMPLETED","FAILED","INPUT_REJECTED","INTERRUPTED").contains(accepted.status()))
            throw new FastApiResponseContractException("Data returned an invalid multi-event job registration");
        tx.executeWithoutResult(status->{
            requireLease(claim);
            int changed=jdbc.update("update td_multi_event_investigation_runs set data_job_id=?,status='DATA_PENDING',failure_code=null,lease_owner=null,lease_until=null,updated_at=utc_timestamp(6),row_version=row_version+1 where id=? and status='RUNNING' and fence_token=? and lease_owner=?",
                    accepted.jobId().toString(),claim.id().toString(),claim.fence(),owner(claim));
            if(changed!=1)throw new Blocked("RUN_LEASE_LOST");
        });
    }

    private Exp3ArtifactStored exp3ArtifactStored(UUID runId) {
        List<Exp3ArtifactStored> values=jdbc.query("""
                select exp3_quantity_artifact_id,exp3_quantity_artifact_object_version,
                       exp3_quantity_artifact_sha256,exp3_quantity_artifact_record_count
                from td_multi_event_investigation_runs where id=?
                """,(rs,n)->{
                    String id=rs.getString(1),version=rs.getString(2),sha=rs.getString(3);Long count=nullableLong(rs,4);
                    if(id==null&&version==null&&sha==null&&count==null)return null;
                    if(id==null||version==null||sha==null||count==null)throw new Blocked("EXP3_QUANTITY_ARTIFACT_METADATA_INVALID");
                    return new Exp3ArtifactStored(id,version,sha,count);
                },runId.toString());
        if(values.size()!=1)throw new Blocked("EXP3_QUANTITY_ARTIFACT_METADATA_INVALID");
        Exp3ArtifactStored value=values.getFirst();
        if(value==null)return null;
        if(!value.artifactId().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
                ||value.objectVersion().isBlank()||value.objectVersion().length()>255
                ||!value.sha256().matches("[0-9a-f]{64}")||value.recordCount()<1||value.recordCount()>MAX_EXP3_QUANTITY_RECORDS)
            throw new Blocked("EXP3_QUANTITY_ARTIFACT_METADATA_INVALID");
        return value;
    }

    static String dataJobIdempotencyKey(UUID runId){return "mei-"+runId;}

    private RunInput runInput(Claim claim){
        return jdbc.query("select tenant_id,ledger_version_set_digest,supplier_namespace,hmac_purpose,hmac_key_version,score_version,projection_version,analysis_as_of,analysis_start_at,analysis_end_at from td_multi_event_investigation_runs where id=? and tenant_id=?",
                (rs,n)->new RunInput(uuid(rs.getString(1)),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),time(rs,8),time(rs,9),time(rs,10)),
                claim.id().toString(),claim.tenantId().toString()).stream().findFirst().orElseThrow(()->new Blocked("RUN_MISSING"));
    }

    private void heartbeat(Claim claim){
        int changed=jdbc.update("update td_multi_event_investigation_runs set lease_until=date_add(utc_timestamp(6),interval 30 minute),updated_at=utc_timestamp(6) where id=? and status='RUNNING' and fence_token=? and lease_owner=?",
                claim.id().toString(),claim.fence(),owner(claim));
        if(changed!=1)throw new Blocked("RUN_LEASE_LOST");
    }

    private long artifactByteLimit(){return maxArtifactBytes<1?0:Math.min(maxArtifactBytes,DEFAULT_MAX_ARTIFACT_BYTES);}

    private void pollAndCollect(Claim claim) {
        MultiEventAnalysisDto.ArtifactStatus status=data.multiEventJobStatus(claim.dataJobId());
        if(status==null||!claim.dataJobId().equals(status.jobId())) throw new FastApiResponseContractException("Data returned a mismatched multi-event job status");
            if(!Objects.equals(runInput(claim).ledgerDigest(),status.ledgerVersionSetDigest())
                    ||status.inputRecordCount()<0||status.processedRecordCount()<0||status.processedRecordCount()>status.inputRecordCount()
                    ||(status.candidateCount()!=null&&(status.candidateCount()<0||status.candidateCount()>10_000)))
            throw new FastApiResponseContractException("Data returned invalid multi-event job counters");
        switch(status.status()) {
            case "QUEUED", "RUNNING" -> markDataPending(claim);
            case "COMPLETED" -> {
                if(claim.artifactRecordCount()==null||status.inputRecordCount()!=claim.artifactRecordCount()
                        ||status.processedRecordCount()!=claim.artifactRecordCount()||status.candidateCount()==null)
                    throw new FastApiResponseContractException("Data did not process the complete fixed artifact");
                if(status.algorithmVersion()==null||!status.algorithmVersion().matches("^gds-[0-9]+(?:\\.[0-9]+){1,2}$"))
                    throw new FastApiResponseContractException("Data returned an invalid GDS algorithm version");
                int candidates=collectResultPages(claim,status.candidateCount());
                completeArtifactRun(claim,status.algorithmVersion(),candidates);
            }
            case "FAILED", "INTERRUPTED" -> {
                String failureCode=status.failureCode();
                if(failureCode!=null&&Set.of("MULTI_EVENT_CANDIDATE_MEMBER_ROW_BUDGET_EXCEEDED",
                        "MULTI_EVENT_RELATIONSHIP_MEMBER_ROW_BUDGET_EXCEEDED",
                        "CANDIDATE_EVIDENCE_BUDGET_EXCEEDED").contains(failureCode))
                    throw new Blocked(failureCode);
                retryDataJob(claim);
            }
            case "INPUT_REJECTED" -> throw new Blocked("DATA_INPUT_REJECTED");
            case "CANCELLED" -> throw new Blocked("DATA_JOB_CANCELLED");
            default -> throw new FastApiResponseContractException("Data returned an unknown multi-event job status");
        }
    }

    void retryDataJob(Claim claim) {
        if(claim.attemptCount()>=3) throw new Blocked("DATA_RETRY_LIMIT_EXCEEDED");
        var accepted=data.retryMultiEventJob(claim.dataJobId());
        if(accepted==null||!claim.dataJobId().equals(accepted.jobId())
                ||!Set.of("QUEUED","RUNNING").contains(accepted.status()))
            throw new FastApiResponseContractException("Data did not accept a retry for the fixed job");
        tx.executeWithoutResult(status->{
            requireLease(claim);
            int changed=jdbc.update("update td_multi_event_investigation_runs set status='DATA_PENDING',attempt_count=attempt_count+1,lease_owner=null,lease_until=null,failure_code=null,updated_at=utc_timestamp(6),row_version=row_version+1 where id=? and status='RUNNING' and fence_token=? and lease_owner=? and attempt_count<3",
                    claim.id().toString(),claim.fence(),owner(claim));
            if(changed!=1)throw new Blocked("RUN_LEASE_LOST");
        });
    }

    private void markDataPending(Claim claim) {
        tx.executeWithoutResult(status->{
            requireLease(claim);
            int changed=jdbc.update("update td_multi_event_investigation_runs set status='DATA_PENDING',lease_owner=null,lease_until=null,updated_at=utc_timestamp(6),row_version=row_version+1 where id=? and status='RUNNING' and fence_token=? and lease_owner=?",
                    claim.id().toString(),claim.fence(),owner(claim));
            if(changed!=1)throw new Blocked("RUN_LEASE_LOST");
        });
    }

    void markQueueFullPending(Claim claim){
        tx.executeWithoutResult(status->{
            requireLease(claim);
            int changed=jdbc.update("update td_multi_event_investigation_runs set status='DATA_PENDING',failure_code=null,lease_owner=null,lease_until=null,updated_at=utc_timestamp(6),row_version=row_version+1 where id=? and status='RUNNING' and fence_token=? and lease_owner=?",
                    claim.id().toString(),claim.fence(),owner(claim));
            if(changed!=1)throw new Blocked("RUN_LEASE_LOST");
        });
    }

    private int collectResultPages(Claim claim,int expectedCandidates) {
        List<Scope> scopes=scopesForWorker(claim.id());
        RunInput input=runInput(claim);
        Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes=new java.util.HashMap<>();
        for(Scope scope:scopes) {
            var dto=new MultiEventAnalysisDto.LedgerScope(scope.externalEventRef(),scope.performanceId(),scope.versionId(),scope.sourceBatchId(),scope.policySnapshotId());
            fixedScopes.put(scopeKey(dto),dto);
        }
        Map<String,CandidateBudget> budgets=preflightCandidatePages(claim,input,fixedScopes,expectedCandidates);
        tx.executeWithoutResult(txStatus->{
            requireLease(claim);
            jdbc.update("delete from td_multi_event_investigation_relationship_sources where run_id=?",claim.id().toString());
            jdbc.update("delete from td_multi_event_investigation_relationship_members where run_id=?",claim.id().toString());
            jdbc.update("delete from td_multi_event_investigation_relationships where run_id=?",claim.id().toString());
            jdbc.update("delete from td_multi_event_investigation_members where run_id=?",claim.id().toString());
            jdbc.update("delete from td_multi_event_investigation_resource_links where run_id=?",claim.id().toString());
            jdbc.update("delete from td_multi_event_investigation_candidates where run_id=?",claim.id().toString());
        });
        Map<String,MultiEventAnalysisDto.CandidateSummary> linkedCandidates=new java.util.TreeMap<>();
        String cursor=null;
        Set<String> seenCursors=new HashSet<>(),seenCandidates=new HashSet<>();
        int total=-1,received=0;
        do {
            MultiEventAnalysisDto.CandidatePage page=data.multiEventCandidatePage(claim.dataJobId(),cursor);
            validateCandidateEnvelope(page,claim,input.ledgerDigest(),cursor,total);
            if(page.totalCount()!=expectedCandidates)
                throw new FastApiResponseContractException("Data candidate total does not match completed job status");
            if(total<0) {
                total=page.totalCount();
                if(total>10_000) throw new FastApiResponseContractException("Data returned too many multi-event candidates");
            }
            for(var candidate:page.records()) {
                if(candidate==null||candidate.candidateId()==null||!seenCandidates.add(candidate.candidateId()))
                    throw new FastApiResponseContractException("Data returned a duplicate or invalid candidate page row");
                validateCandidateSummary(candidate,fixedScopes,input.scoreVersion(),input.projectionVersion());
                CandidateBudget budget=budgets.get(candidate.candidateId());
                if(budget==null||budget.memberCount()!=candidate.distinctAccountCount())
                    throw new FastApiResponseContractException("Data candidate changed after row-budget preflight");
                insertCandidateSummary(claim,candidate);
                int memberCount=collectMembers(claim,candidate,fixedScopes,input);
                if(memberCount!=candidate.distinctAccountCount()) throw new FastApiResponseContractException("Data candidate member pages are incomplete");
                int memberEvidenceCount=collectMemberEvidence(claim,candidate,input);
                if(memberEvidenceCount!=memberCount)throw new FastApiResponseContractException("Data candidate member evidence pages are incomplete");
                verifyAvailableSignals(claim,candidate,input);
                if(EXP3_SCORE_VERSION.equals(input.scoreVersion()))
                    linkedCandidates.put(candidate.candidateId(),candidate);
                Double baseline=baselineMaxScore(claim.id(),candidate.candidateId(),candidate.distinctAccountCount(),candidate.sourceScopes());
                tx.executeWithoutResult(txStatus->{
                    requireLease(claim);
                    jdbc.update("update td_multi_event_investigation_candidates set baseline_max_score=? where run_id=? and candidate_id=?",
                            baseline,claim.id().toString(),candidate.candidateId());
                });
                RelationshipImportSummary relationshipImport=collectRelationships(claim,candidate,fixedScopes,input);
                if(relationshipImport.observations()!=candidate.verifiedRelationshipCount()
                        ||relationshipImport.memberRows()!=budget.relationshipMemberRows())
                    throw new FastApiResponseContractException("Data relationship pages do not match candidate source counts");
                if(received>=10_000) throw new FastApiResponseContractException("Data returned too many multi-event candidates");
                received++;
            }
            cursor=page.nextCursor();
            if(cursor!=null&&!seenCursors.add(cursor)) throw new FastApiResponseContractException("Data repeated a multi-event candidate cursor");
        } while(cursor!=null);
        if(total<0||received!=total||!seenCandidates.equals(budgets.keySet()))
            throw new FastApiResponseContractException("Data candidate page totals are incomplete or changed after preflight");
        Integer stored=jdbc.queryForObject("select count(*) from td_multi_event_investigation_candidates where run_id=?",Integer.class,claim.id().toString());
        if(stored==null||stored!=total) throw new FastApiResponseContractException("Stored multi-event candidate count does not match Data");
        verifyAndPersistResourceContinuityLinks(claim,input,scopes,linkedCandidates);
        validateStoredFamilyMetadata(claim.id(),total);
        return total;
    }

    private Map<String,CandidateBudget> preflightCandidatePages(Claim claim,RunInput input,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes,int expectedCandidates) {
        Map<String,CandidateBudget> budgets=new java.util.HashMap<>();
        Set<String> seenCursors=new HashSet<>();
        String cursor=null;
        int total=-1,received=0;
        long memberRows=0,relationshipMemberRows=0;
        do {
            MultiEventAnalysisDto.CandidatePage page=data.multiEventCandidatePage(claim.dataJobId(),cursor);
            validateCandidateEnvelope(page,claim,input.ledgerDigest(),cursor,total);
            if(page.totalCount()!=expectedCandidates)
                throw new FastApiResponseContractException("Data candidate total does not match completed job status");
            if(total<0)total=page.totalCount();
            for(var candidate:page.records()) {
                if(candidate==null||candidate.candidateId()==null||budgets.containsKey(candidate.candidateId()))
                    throw new FastApiResponseContractException("Data returned a duplicate or invalid candidate during preflight");
                validateCandidateSummary(candidate,fixedScopes,input.scoreVersion(),input.projectionVersion());
                if(candidate.distinctAccountCount()>MAX_IMPORTED_MEMBER_ROWS-memberRows)
                    throw new Blocked("MULTI_EVENT_CANDIDATE_MEMBER_ROW_BUDGET_EXCEEDED");
                memberRows+=candidate.distinctAccountCount();
                long candidateRelationshipRows=preflightRelationshipPages(claim,candidate,input,fixedScopes);
                if(candidateRelationshipRows>MAX_IMPORTED_RELATIONSHIP_MEMBER_ROWS-relationshipMemberRows)
                    throw new Blocked("MULTI_EVENT_RELATIONSHIP_MEMBER_ROW_BUDGET_EXCEEDED");
                relationshipMemberRows+=candidateRelationshipRows;
                budgets.put(candidate.candidateId(),new CandidateBudget(candidate.distinctAccountCount(),candidateRelationshipRows));
                received++;
            }
            cursor=page.nextCursor();
            if(cursor!=null&&!seenCursors.add(cursor))
                throw new FastApiResponseContractException("Data repeated a multi-event candidate preflight cursor");
        } while(cursor!=null);
        if(total!=expectedCandidates||received!=expectedCandidates)
            throw new FastApiResponseContractException("Data candidate preflight totals are incomplete");
        return Map.copyOf(budgets);
    }

    private long preflightRelationshipPages(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,RunInput input,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes) {
        String cursor=null;
        Set<String> seenCursors=new HashSet<>(),signals=new HashSet<>(),relationshipIds=new HashSet<>();
        int total=-1,received=0;
        long memberRows=0;
        do {
            MultiEventAnalysisDto.RelationshipPage page=data.multiEventRelationshipPage(claim.dataJobId(),candidate.candidateId(),cursor);
            if(page==null||!claim.dataJobId().equals(page.jobId())||!candidate.candidateId().equals(page.candidateId())
                    ||!Objects.equals(input.ledgerDigest(),page.ledgerVersionSetDigest())||!Objects.equals(cursor,page.cursor())
                    ||page.totalCount()<0||page.totalCount()>RELATIONSHIP_TYPES.size()||(total>=0&&total!=page.totalCount())
                    ||page.records()==null||page.records().size()>MEMBER_PAGE_SIZE)
                throw new FastApiResponseContractException("Data returned an invalid multi-event relationship preflight page");
            if(total<0)total=page.totalCount();
            validatePageCursor(cursor,page.nextCursor(),total,page.records().size());
            for(var relation:page.records()) {
                validateRelationshipSummary(candidate,relation,fixedScopes);
                if(!signals.add(relation.signalType())||!relationshipIds.add(relation.relationshipId()))
                    throw new FastApiResponseContractException("Data returned duplicate relationship evidence during preflight");
                memberRows+=relation.accountCount();
                received++;
            }
            cursor=page.nextCursor();
            if(cursor!=null&&!seenCursors.add(cursor))
                throw new FastApiResponseContractException("Data repeated a relationship preflight cursor");
        } while(cursor!=null);
        if(total<0||received!=total||!relationshipSignalsConsistent(signals,candidate))
            throw new FastApiResponseContractException("Data relationship preflight does not match candidate signals");
        return memberRows;
    }

    private void validateStoredFamilyMetadata(UUID runId,int expectedCount){
        List<FamilyRow> rows=jdbc.query("""
                select candidate_id,distinct_account_count,investigation_score,family_id,parent_candidate_id,child_count,family_score
                from td_multi_event_investigation_candidates where run_id=? order by candidate_id
                """,(rs,n)->new FamilyRow(rs.getString(1),rs.getInt(2),rs.getDouble(3),rs.getString(4),rs.getString(5),rs.getInt(6),rs.getObject(7,Double.class)),runId.toString());
        if(rows.size()!=expectedCount)throw new FastApiResponseContractException("Stored candidate family rows are incomplete");
        Map<String,FamilyRow> byId=rows.stream().collect(Collectors.toMap(FamilyRow::candidateId,value->value));
        Map<String,String> parents=new java.util.HashMap<>();
        for(FamilyRow row:rows){
            List<String> supersets=jdbc.query("""
                    select sup.candidate_id from td_multi_event_investigation_members child
                    join td_multi_event_investigation_members sup_member
                      on sup_member.run_id=child.run_id and sup_member.account_reference_hmac=child.account_reference_hmac
                    join td_multi_event_investigation_candidates sup
                      on sup.run_id=sup_member.run_id and sup.candidate_id=sup_member.candidate_id
                    where child.run_id=? and child.candidate_id=? and sup.candidate_id<>?
                      and sup.distinct_account_count>?
                    group by sup.candidate_id,sup.distinct_account_count
                    having count(*)=?
                    order by sup.distinct_account_count,sup.candidate_id limit 1
                    """,(rs,n)->rs.getString(1),runId.toString(),row.candidateId(),row.candidateId(),row.memberCount(),row.memberCount());
            parents.put(row.candidateId(),supersets.isEmpty()?null:supersets.get(0));
        }
        Map<String,Integer> childCounts=new java.util.HashMap<>();
        Map<String,String> roots=new java.util.HashMap<>();
        Map<String,Double> familyScores=new java.util.HashMap<>();
        for(String candidateId:byId.keySet())childCounts.put(candidateId,0);
        for(String parent:parents.values())if(parent!=null)childCounts.compute(parent,(key,value)->value==null?1:value+1);
        for(String candidateId:byId.keySet()){
            List<String> path=new java.util.ArrayList<>();
            String root=candidateId;
            while(parents.get(root)!=null&&!roots.containsKey(root)){
                path.add(root);
                root=parents.get(root);
            }
            String resolvedRoot=roots.getOrDefault(root,root);
            roots.put(candidateId,resolvedRoot);
            for(String item:path)roots.put(item,resolvedRoot);
        }
        for(String candidateId:byId.keySet()){
            familyScores.merge(roots.get(candidateId),byId.get(candidateId).score(),Math::max);
        }
        for(FamilyRow row:rows){
            String candidateId=row.candidateId();Double familyScore=row.familyScore();
            if(!Objects.equals(roots.get(candidateId),row.familyId())
                    ||!Objects.equals(parents.get(candidateId),row.parentCandidateId())
                    ||!Objects.equals(childCounts.get(candidateId),row.childCount())
                    ||familyScore==null||Math.abs(familyScore-familyScores.get(roots.get(candidateId)))>1e-9)
                throw new FastApiResponseContractException("Data candidate family metadata does not match persisted account sets");
        }
    }

    private void completeArtifactRun(Claim claim,String algorithmVersion,int expectedCandidates) {
        tx.executeWithoutResult(status->{
            requireLease(claim);
            Integer candidates=jdbc.queryForObject("select count(*) from td_multi_event_investigation_candidates where run_id=?",Integer.class,claim.id().toString());
            if(candidates==null||candidates!=expectedCandidates) throw new Blocked("RESULT_CANDIDATE_COUNT_MISMATCH");
            validateStoredFamilyMetadata(claim.id(),expectedCandidates);
            int updated=jdbc.update("update td_multi_event_investigation_runs set status='COMPLETED',failure_code=null,analysis_algorithm_version=?,lease_owner=null,lease_until=null,completed_at=utc_timestamp(6),updated_at=utc_timestamp(6),row_version=row_version+1 where id=? and status='RUNNING' and fence_token=? and lease_owner=?",
                    algorithmVersion,claim.id().toString(),claim.fence(),owner(claim));
            if(updated!=1)throw new Blocked("RUN_LEASE_LOST");
        });
    }

    private static void requireCompleted(Run run){if(!"COMPLETED".equals(run.status()))throw incomplete("MULTI_EVENT_RESULTS_NOT_AVAILABLE");}

    private void insertCandidateSummary(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate) {
        String breakdown=write(candidate.scoreBreakdown()),available=write(candidate.availableSignals()),excluded=write(candidate.excludedSignals()),unavailable=write(candidate.unavailableSignals()),normal=write(candidate.normalSharingPossibilities());
        String reasons=write(candidate.reasons());
        tx.executeWithoutResult(status->{
            requireLease(claim);
            jdbc.update("""
                    insert into td_multi_event_investigation_candidates(
                      run_id,candidate_id,priority_band,investigation_score,baseline_max_score,distinct_account_count,
                      distinct_event_count,distinct_performance_count,verified_relationship_count,family_id,
                      parent_candidate_id,child_count,family_score,reasons_json,score_breakdown_json,available_signals_json,
                      excluded_signals_json,unavailable_signals_json,normal_sharing_json)
                    values(?,?,?,?,null,?,?,?,?,?,?,?,?,cast(? as json),cast(? as json),cast(? as json),cast(? as json),cast(? as json),cast(? as json))
                    """,
                    claim.id().toString(),candidate.candidateId(),candidate.priorityBand(),candidate.scoreBreakdown().score(),
                    candidate.distinctAccountCount(),candidate.distinctEventCount(),candidate.distinctPerformanceCount(),
                    candidate.verifiedRelationshipCount(),candidate.familyId(),candidate.parentCandidateId(),candidate.childCount(),
                    candidate.familyScore(),reasons,breakdown,available,excluded,unavailable,normal);
        });
    }

    private void validateCandidateEnvelope(MultiEventAnalysisDto.CandidatePage page,Claim claim,
            String ledgerDigest,String requestedCursor,int priorTotal) {
        if(page==null||!claim.dataJobId().equals(page.jobId())
                ||!Objects.equals(ledgerDigest,page.ledgerVersionSetDigest())
                ||!Objects.equals(requestedCursor,page.cursor())||page.totalCount()<0||page.totalCount()>10_000
                ||(priorTotal>=0&&page.totalCount()!=priorTotal)||page.records()==null||page.records().size()>RESULT_PAGE_SIZE)
            throw new FastApiResponseContractException("Data returned an invalid multi-event candidate page envelope");
        validatePageCursor(requestedCursor,page.nextCursor(),page.totalCount(),page.records().size());
    }

    void validateCandidateSummary(MultiEventAnalysisDto.CandidateSummary candidate,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes) {
        validateCandidateSummary(candidate,fixedScopes,SCORE_VERSION);
    }

    void validateCandidateSummary(MultiEventAnalysisDto.CandidateSummary candidate,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes,String expectedScoreVersion) {
        validateCandidateSummary(candidate,fixedScopes,expectedScoreVersion,projectionVersion(expectedScoreVersion));
    }

    void validateCandidateSummary(MultiEventAnalysisDto.CandidateSummary candidate,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes,String expectedScoreVersion,String expectedProjection) {
        boolean exp3=EXP3_SCORE_VERSION.equals(expectedScoreVersion);
        // E1 단계는 E2를 적용하지 않으므로 직접 링크와 RESOURCE_CONTINUITY가 있으면 안 됩니다.
        boolean e2Applied=!exp3||!"E1".equals(exp3StageOf(expectedProjection));
        if(candidate.candidateId()==null||!candidate.candidateId().matches("multi-[a-f0-9]{64}")
                ||!expectedScoreVersion.equals(candidate.scoreVersion())
                ||!Objects.equals(expectedProjection,candidate.projectionVersion())
                ||!Set.of("HIGH","MEDIUM","LOW").contains(candidate.priorityBand())
                ||candidate.distinctAccountCount()<2||candidate.distinctAccountCount()>50_000
                ||candidate.distinctEventCount()<1||candidate.distinctPerformanceCount()<(exp3?1:2)
                ||candidate.verifiedRelationshipCount()<(exp3?0:1)||candidate.sourceScopes()==null||candidate.sourceScopes().size()<(exp3?1:2)
                ||candidate.familyId()==null||!candidate.familyId().matches("multi-[a-f0-9]{64}")
                ||candidate.parentCandidateId()!=null&&!candidate.parentCandidateId().matches("multi-[a-f0-9]{64}")
                ||candidate.parentCandidateId()!=null&&candidate.parentCandidateId().equals(candidate.candidateId())
                ||candidate.childCount()<0||candidate.familyScore()==null||!Double.isFinite(candidate.familyScore())
                ||candidate.familyScore()<0||candidate.familyScore()>1
                ||candidate.availableSignals()==null||candidate.excludedSignals()==null||candidate.unavailableSignals()==null
                ||candidate.normalSharingPossibilities()==null||candidate.scoreBreakdown()==null
                ||!sourceScopesValid(candidate.sourceScopes(),fixedScopes,null))
            throw new FastApiResponseContractException("Data returned an invalid multi-event candidate summary");
        long events=candidate.sourceScopes().stream().map(MultiEventAnalysisDto.LedgerScope::eventId).distinct().count();
        long performances=candidate.sourceScopes().stream().map(MultiEventAnalysisDto.LedgerScope::performanceId).distinct().count();
        if(events!=candidate.distinctEventCount()||performances!=candidate.distinctPerformanceCount())
            throw new FastApiResponseContractException("Data candidate counts do not match its fixed source scopes");
        // 점수 구성 신호는 exp2 신호 10종이며 결제와 망 유형별 IP 시간창을 포함합니다.
        Set<String> allowedSignals=exp3?EXP3_SIGNALS:EXP2_SIGNALS;
        if(candidate.availableSignals().isEmpty()||candidate.availableSignals().stream().anyMatch(s->!allowedSignals.contains(s))
                ||candidate.availableSignals().size()!=Set.copyOf(candidate.availableSignals()).size()
                ||candidate.excludedSignals().stream().anyMatch(s->!allowedSignals.contains(s))
                ||candidate.unavailableSignals().stream().anyMatch(s->!UNAVAILABLE_SIGNALS.contains(s))
                ||candidate.unavailableSignals().stream().anyMatch(candidate.availableSignals()::contains))
            throw new FastApiResponseContractException("Data candidate signal lists are invalid");
        validateReasonSummary(candidate.reasons(),candidate.distinctAccountCount(),candidate.distinctPerformanceCount(),candidate.sourceScopes(),candidate.availableSignals(),expectedScoreVersion);
        var score=candidate.scoreBreakdown();
        double[] parts={score.L(),score.G(),score.B(),score.Q(),score.R(),score.score()};
        for(double value:parts)if(!Double.isFinite(value)||value<0||value>1)
            throw new FastApiResponseContractException("Data candidate score is outside its valid range");
        if(candidate.familyScore()+1e-9<score.score())throw new FastApiResponseContractException("Data family score is below an individual candidate score");
        // 사전 등록 정의: R = min((서로 다른 회차 수 - 1) / 3, 1)
        double expectedRecurrence=Math.min((candidate.distinctPerformanceCount()-1)/3.0,1.0);
        double expectedBehavior=.5*score.Q()+.5*score.R();
        // E2 링크가 있으면 R은 P0와 자격을 통과한 직접 이웃 P0의 합집합 회차 수로 계산합니다(사전등록 P_R3).
        Double e2Recurrence=validateResourceContinuityLinks(candidate,fixedScopes,exp3,e2Applied);
        if(Math.abs(score.R()-(e2Recurrence==null?expectedRecurrence:e2Recurrence))>1e-9
                ||Math.abs(score.B()-expectedBehavior)>1e-9
                ||!roundedScoreConsistent(score.score(),score.L()*score.G()*score.B())
                ||!Set.of("VERIFIED","NEUTRAL_NO_POLICY").contains(score.quantityStatus()))
            throw new FastApiResponseContractException("Data candidate score breakdown is inconsistent");
        String band=score.score()>=.40?"HIGH":score.score()>=.20?"MEDIUM":"LOW";
        if(!band.equals(candidate.priorityBand())) throw new FastApiResponseContractException("Data candidate priority band is inconsistent");
    }

    static final Set<String> E2_REVALIDATED_RESOURCE_TYPES=Set.of("device_id_hash","refund_account_hash");

    /**
     * E2 링크의 형식, 방향별 자격과 근거 회차를 검증하고 링크가 있으면 기대 R을 돌려줍니다.
     * 두 유형 이상 공유는 양 endpoint 모두 통과하고, 한 유형 공유는 검증 Q 0.95 이상인 endpoint만 통과합니다.
     * 원장 기준 공유 자원과 P0 재검증은 모든 후보를 저장한 뒤 verifyAndPersistResourceContinuityLinks에서 합니다.
     */
    Double validateResourceContinuityLinks(MultiEventAnalysisDto.CandidateSummary candidate,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes,boolean exp3){
        return validateResourceContinuityLinks(candidate,fixedScopes,exp3,true);
    }

    Double validateResourceContinuityLinks(MultiEventAnalysisDto.CandidateSummary candidate,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes,boolean exp3,boolean e2Applied){
        if(!e2Applied&&((candidate.resourceContinuityLinks()!=null&&!candidate.resourceContinuityLinks().isEmpty())
                ||(candidate.availableSignals()!=null&&candidate.availableSignals().contains("RESOURCE_CONTINUITY"))))
            throw new FastApiResponseContractException("Data returned resource-continuity evidence for a stage without E2");
        var links=candidate.resourceContinuityLinks()==null?List.<MultiEventAnalysisDto.ResourceContinuityLink>of():candidate.resourceContinuityLinks();
        var active=candidate.resourceContinuityActiveScopes()==null?List.<MultiEventAnalysisDto.LedgerScope>of():candidate.resourceContinuityActiveScopes();
        Double q=candidate.resourceContinuityVerifiedQ();
        boolean signal=candidate.availableSignals()!=null&&candidate.availableSignals().contains("RESOURCE_CONTINUITY");
        if(!exp3){
            if(!links.isEmpty()||!active.isEmpty()||q!=null)
                throw new FastApiResponseContractException("Data returned exp3 recurrence context for a non-exp3 candidate");
            return null;
        }
        // 사전등록 R3: 모든 exp3 후보는 P0(ACTIVE 보유 회차)를 보내며 P0가 비면 R3=0이다.
        if(candidate.resourceContinuityActiveScopes()==null||(!active.isEmpty()&&!sourceScopesValid(active,fixedScopes,null))
                ||(q!=null&&(!Double.isFinite(q)||q<0||q>1)))
            throw new FastApiResponseContractException("Data returned invalid resource-continuity context");
        if(links.isEmpty()){
            if(signal)throw new FastApiResponseContractException("Data resource-continuity signal has no direct candidate links");
            return recurrenceFromScopes(active,List.of());
        }
        if(!signal||links.size()>500||active.isEmpty())
            throw new FastApiResponseContractException("Data returned invalid resource-continuity context");
        boolean qPasses=q!=null&&q>=.95;
        String previous=null;
        Set<String> scopePerformances=new HashSet<>();
        for(var scope:active)scopePerformances.add(scope.eventId()+"|"+scope.performanceId());
        for(var link:links){
            if(link==null||link.neighborCandidateId()==null||!link.neighborCandidateId().matches("multi-[a-f0-9]{64}")
                    ||link.neighborCandidateId().equals(candidate.candidateId())
                    ||(previous!=null&&previous.compareTo(link.neighborCandidateId())>=0)
                    ||link.endpointQualified()==null||link.neighborEndpointQualified()==null
                    ||(!link.endpointQualified()&&!link.neighborEndpointQualified())
                    ||link.sharedResourceTypes()==null||link.sharedResourceTypes().isEmpty()
                    ||!E2_REVALIDATED_RESOURCE_TYPES.containsAll(link.sharedResourceTypes())
                    ||!link.sharedResourceTypes().equals(link.sharedResourceTypes().stream().distinct().sorted().toList())
                    ||!sourceScopesValid(link.neighborActiveScopes(),fixedScopes,null))
                throw new FastApiResponseContractException("Data returned an invalid resource-continuity link");
            previous=link.neighborCandidateId();
            String expectedBasis;
            if(link.sharedResourceTypes().size()>=2){
                if(!link.endpointQualified()||!link.neighborEndpointQualified())
                    throw new FastApiResponseContractException("Data multi-type resource link must qualify both endpoints");
                expectedBasis="MULTI_TYPE_SHARED";
            }else{
                if(link.endpointQualified()!=qPasses)
                    throw new FastApiResponseContractException("Data single-type resource link does not follow its verified-Q condition");
                expectedBasis=qPasses?"SINGLE_TYPE_VERIFIED_Q":"NOT_QUALIFIED";
            }
            if(!expectedBasis.equals(link.qualificationBasis()))
                throw new FastApiResponseContractException("Data resource link qualification basis is inconsistent");
            if(link.endpointQualified())
                for(var scope:link.neighborActiveScopes())scopePerformances.add(scope.eventId()+"|"+scope.performanceId());
        }
        return Math.min((scopePerformances.size()-1)/3.0,1.0);
    }

    /**
     * 사전등록 S = round(L x G x B, 4)를 확인합니다. Data는 Python round(가장 가까운 짝수 쪽)를 쓰므로
     * 원시값이 정확히 반올림 경계에 있으면 위쪽 반올림과 0.0001 다를 수 있습니다. 소수 넷째 자리 값이고
     * 원시값과의 차이가 반올림 단위의 절반 이내면 일치로 봅니다.
     */
    static boolean roundedScoreConsistent(double reported,double raw){
        double scaled=reported*10_000.0;
        return Math.abs(scaled-Math.rint(scaled))<=1e-6&&Math.abs(reported-raw)<=0.00005+1e-12;
    }

    /** P0와 자격을 통과한 이웃 P0의 고유 회차 수로 R3를 계산합니다. P0가 비면 0입니다. */
    static double recurrenceFromScopes(List<MultiEventAnalysisDto.LedgerScope> own,List<MultiEventAnalysisDto.LedgerScope> neighbors){
        if(own.isEmpty())return 0.0;
        Set<String> performances=new HashSet<>();
        for(var scope:own)performances.add(scope.eventId()+"|"+scope.performanceId());
        for(var scope:neighbors)performances.add(scope.eventId()+"|"+scope.performanceId());
        return Math.min((performances.size()-1)/3.0,1.0);
    }

    void validateReasonSummary(List<MultiEventAnalysisDto.EvidenceReason> reasons,int memberCount,int performanceCount,
            List<MultiEventAnalysisDto.LedgerScope> scopes,List<String> availableSignals){
        validateReasonSummary(reasons,memberCount,performanceCount,scopes,availableSignals,SCORE_VERSION);
    }

    void validateReasonSummary(List<MultiEventAnalysisDto.EvidenceReason> reasons,int memberCount,int performanceCount,
            List<MultiEventAnalysisDto.LedgerScope> scopes,List<String> availableSignals,String scoreVersion){
        boolean exp3=EXP3_SCORE_VERSION.equals(scoreVersion);
        if(reasons==null||reasons.size()>10)throw new FastApiResponseContractException("Data returned invalid candidate reason rows");
        Set<String> availablePerformances=scopes.stream().map(scope->scope.performanceId().toString()).collect(Collectors.toSet());
        Set<String> seenCodes=new HashSet<>();Set<Integer> ranks=new HashSet<>();
        for(var reason:reasons){
            if(reason==null||!EVIDENCE_REASON_CODES.contains(reason.code())||!seenCodes.add(reason.code())
                    ||reason.count()<1||reason.count()>memberCount||reason.performances()==null||reason.performances().isEmpty()
                    ||reason.performances().size()>availablePerformances.size()
                    ||new HashSet<>(reason.performances()).size()!=reason.performances().size()
                    ||!availablePerformances.containsAll(reason.performances())||reason.strengthRank()<1
                    ||reason.strengthRank()>reasons.size()||!ranks.add(reason.strengthRank()))
                throw new FastApiResponseContractException("Data returned an invalid candidate evidence reason");
            boolean supported=switch(reason.code()){
                case "SHARED_REFUND_ACCOUNT"->availableSignals.contains("refund_account_hash");
                case "SHARED_PHONE"->availableSignals.contains("phone_hash");
                case "SHARED_DEVICE"->availableSignals.contains("device_id_hash");
                case "SHARED_ADDRESS"->availableSignals.contains("address_hash");
                case "IP_SAME_WINDOW"->availableSignals.stream().anyMatch(signal->signal.startsWith("ip_window:"));
                case "REPEATED_PERFORMANCES"->reason.count()==memberCount
                        &&new HashSet<>(reason.performances()).equals(availablePerformances)
                        &&reason.performances().size()==performanceCount;
                case "REBOOK_CHAIN"->exp3&&availableSignals.contains("REBOOK_CHAIN");
                case "RESOURCE_CONTINUITY"->exp3&&availableSignals.contains("RESOURCE_CONTINUITY");
                case "HIGH_QUANTITY"->exp3&&reason.performances().size()>=2;
                default->false;
            };
            if(!supported)throw new FastApiResponseContractException("Data returned a candidate reason inconsistent with its fixed scope");
        }
        if(ranks.size()!=reasons.size())throw new FastApiResponseContractException("Data candidate reason ranks are incomplete");
        for(int rank=1;rank<=reasons.size();rank++)if(!ranks.contains(rank))
            throw new FastApiResponseContractException("Data candidate reason ranks are not contiguous");
        if(exp3&&availableSignals.contains("REBOOK_CHAIN")
                &&seenCodes.stream().noneMatch("REBOOK_CHAIN"::equals))
            throw new FastApiResponseContractException("Data rebooking signal has no candidate evidence reason");
    }

    void validateMemberEvidence(List<MultiEventAnalysisDto.MemberEvidenceReason> reasons,
            List<MultiEventAnalysisDto.EvidenceReason> candidateReasons,int memberCount,
            List<MultiEventAnalysisDto.LedgerScope> scopes){
        if(reasons==null||reasons.size()>10)throw new FastApiResponseContractException("Data returned invalid member evidence rows");
        Map<String,MultiEventAnalysisDto.EvidenceReason> candidateByCode=candidateReasons.stream()
                .collect(Collectors.toMap(MultiEventAnalysisDto.EvidenceReason::code,value->value));
        Set<String> availablePerformances=scopes.stream().map(scope->scope.performanceId().toString()).collect(Collectors.toSet());
        Set<String> seen=new HashSet<>();
        for(var reason:reasons){
            var candidateReason=reason==null?null:candidateByCode.get(reason.code());
            if(reason==null||candidateReason==null||!seen.add(reason.code())||reason.peerCount()<0
                    ||reason.peerCount()>=memberCount||reason.performances()==null
                    ||new HashSet<>(reason.performances()).size()!=reason.performances().size()
                    ||!availablePerformances.containsAll(reason.performances())
                    ||!candidateReason.performances().containsAll(reason.performances()))
                throw new FastApiResponseContractException("Data returned invalid member evidence");
            if("REPEATED_PERFORMANCES".equals(reason.code())){
                if(reason.peerCount()!=0||reason.performances().size()<2)
                    throw new FastApiResponseContractException("Data returned invalid member recurrence evidence");
            }else if("HIGH_QUANTITY".equals(reason.code())){
                if(reason.peerCount()!=0||reason.performances().size()<2)
                    throw new FastApiResponseContractException("Data returned invalid high-quantity evidence");
            }else if(reason.peerCount()<1||reason.performances().isEmpty()){
                throw new FastApiResponseContractException("Data returned an empty shared-signal member reason");
            }
        }
    }

    private void validateAndPersistMemberReasons(UUID runId,String candidateId,List<String> expectedAccounts,
            List<MultiEventAnalysisDto.MemberEvidence> evidence,List<MultiEventAnalysisDto.EvidenceReason> candidateReasons,
            List<MultiEventAnalysisDto.LedgerScope> sourceScopes){
        if(evidence==null||evidence.size()!=expectedAccounts.size())
            throw new FastApiResponseContractException("Data member reason total does not match its candidate");
        Set<String> remaining=new HashSet<>(expectedAccounts);
        for(var member:evidence){
            if(member==null||member.accountReferenceHmac()==null||!member.accountReferenceHmac().matches("[0-9a-f]{64}")
                    ||!remaining.remove(member.accountReferenceHmac()))
                throw new FastApiResponseContractException("Data returned a missing or duplicate member evidence key");
            validateMemberEvidence(member.reasons(),candidateReasons,expectedAccounts.size(),sourceScopes);
            jdbc.update("insert into td_multi_event_investigation_member_reasons(run_id,candidate_id,account_reference_hmac,reasons_json) values(?,?,?,cast(? as json))",
                    runId.toString(),candidateId,member.accountReferenceHmac(),write(member.reasons()));
        }
        if(!remaining.isEmpty())throw new FastApiResponseContractException("Data member evidence omitted candidate members");
    }

    private int collectMemberEvidence(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,RunInput input){
        Set<String> remaining=new HashSet<>(jdbc.query("select account_reference_hmac from td_multi_event_investigation_members where run_id=? and candidate_id=?",
                (rs,n)->rs.getString(1),claim.id().toString(),candidate.candidateId()));
        String cursor=null;Set<String> seenCursors=new HashSet<>();int total=-1,received=0;
        do{
            MultiEventAnalysisDto.MemberEvidencePage page=data.multiEventMemberEvidencePage(claim.dataJobId(),candidate.candidateId(),cursor);
            if(page==null||!claim.dataJobId().equals(page.jobId())||!candidate.candidateId().equals(page.candidateId())
                    ||!Objects.equals(input.ledgerDigest(),page.ledgerVersionSetDigest())||!Objects.equals(cursor,page.cursor())
                    ||page.totalCount()<0||page.totalCount()>50_000||(total>=0&&total!=page.totalCount())
                    ||page.records()==null||page.records().size()>MEMBER_PAGE_SIZE)
                throw new FastApiResponseContractException("Data returned an invalid multi-event member evidence page");
            if(total<0)total=page.totalCount();
            validatePageCursor(cursor,page.nextCursor(),total,page.records().size());
            if(total!=candidate.distinctAccountCount())throw new FastApiResponseContractException("Data member evidence total does not match its candidate");
            for(var member:page.records()){
                if(member==null||member.accountReferenceHmac()==null||!member.accountReferenceHmac().matches("[0-9a-f]{64}")
                        ||!remaining.remove(member.accountReferenceHmac()))
                    throw new FastApiResponseContractException("Data returned missing or duplicate member evidence");
                validateMemberEvidence(member.reasons(),candidate.reasons(),candidate.distinctAccountCount(),candidate.sourceScopes());
                tx.executeWithoutResult(status->{
                    requireLease(claim);
                    jdbc.update("insert into td_multi_event_investigation_member_reasons(run_id,candidate_id,account_reference_hmac,reasons_json) values(?,?,?,cast(? as json))",
                            claim.id().toString(),candidate.candidateId(),member.accountReferenceHmac(),write(member.reasons()));
                });
                received++;
            }
            cursor=page.nextCursor();
            if(cursor!=null&&!seenCursors.add(cursor))throw new FastApiResponseContractException("Data repeated a multi-event member evidence cursor");
        }while(cursor!=null);
        if(total<0||received!=total||!remaining.isEmpty())throw new FastApiResponseContractException("Data member evidence pages are incomplete");
        return received;
    }

    private int collectMembers(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes,RunInput input) {
        String cursor=null; Set<String> seenCursors=new HashSet<>(); int total=-1,received=0;
        do {
            MultiEventAnalysisDto.MemberPage page=data.multiEventMemberPage(claim.dataJobId(),candidate.candidateId(),cursor);
            if(page==null||!claim.dataJobId().equals(page.jobId())||!candidate.candidateId().equals(page.candidateId())
                    ||!Objects.equals(input.ledgerDigest(),page.ledgerVersionSetDigest())||!Objects.equals(cursor,page.cursor())
                    ||page.totalCount()<0||page.totalCount()>50_000||(total>=0&&total!=page.totalCount())
                    ||page.records()==null||page.records().size()>MEMBER_PAGE_SIZE)
                throw new FastApiResponseContractException("Data returned an invalid multi-event member page envelope");
            if(total<0)total=page.totalCount();
            validatePageCursor(cursor,page.nextCursor(),total,page.records().size());
            if(total!=candidate.distinctAccountCount())throw new FastApiResponseContractException("Data member total does not match its candidate");
            Set<String> local=new HashSet<>();
            for(String account:page.records())if(account==null||!account.matches("[0-9a-f]{64}")||!local.add(account))
                throw new FastApiResponseContractException("Data returned an invalid or duplicate account reference");
            if(!page.records().isEmpty()){
                boolean rebookingCandidate=EXP3_SCORE_VERSION.equals(input.scoreVersion())
                        &&candidate.reasons().stream().anyMatch(reason->"REBOOK_CHAIN".equals(reason.code()));
                validateAccountsExist(page.records(),candidate.sourceScopes(),input,rebookingCandidate);
                tx.executeWithoutResult(status->{
                    requireLease(claim);
                    jdbc.batchUpdate("insert into td_multi_event_investigation_members(run_id,candidate_id,account_reference_hmac) values(?,?,?)",
                            page.records(),MEMBER_PAGE_SIZE,(statement,account)->{statement.setString(1,claim.id().toString());statement.setString(2,candidate.candidateId());statement.setString(3,account);});
                });
            }
            received+=page.records().size(); cursor=page.nextCursor();
            if(cursor!=null&&!seenCursors.add(cursor))throw new FastApiResponseContractException("Data repeated a multi-event member cursor");
        } while(cursor!=null);
        Integer stored=jdbc.queryForObject("select count(*) from td_multi_event_investigation_members where run_id=? and candidate_id=?",Integer.class,claim.id().toString(),candidate.candidateId());
        if(total<0||received!=total||stored==null||stored!=total)throw new FastApiResponseContractException("Data member pages are incomplete or duplicated");
        return stored;
    }

    private void validateAccountsExist(List<String> accounts,List<MultiEventAnalysisDto.LedgerScope> sourceScopes,RunInput input,
            boolean allowVerifiedRebookingParticipants) {
        String scopesJson=write(sourceScopes.stream().map(scope->Map.of("performanceId",scope.performanceId().toString(),"ledgerVersionId",scope.ledgerVersionId().toString())).toList());
        String accountsJson=write(accounts);
        String sql=accountsExistSql(allowVerifiedRebookingParticipants);
        List<Object> args=new ArrayList<>(List.of(scopesJson,accountsJson,
                java.sql.Timestamp.from(input.analysisStartAt().toInstant()),java.sql.Timestamp.from(input.analysisEndAt().toInstant())));
        if(allowVerifiedRebookingParticipants){
            args.add(java.sql.Timestamp.from(input.analysisStartAt().toInstant()));
            args.add(java.sql.Timestamp.from(input.analysisEndAt().toInstant()));
            args.add(input.keyVersion());
        }
        Integer found=jdbc.queryForObject(sql,Integer.class,args.toArray());
        if(found==null||found!=accounts.size())throw new FastApiResponseContractException("Data candidate member is not present in its fixed ledger source");
    }

    /**
     * 후보 구성원이 고정 원장 출처에 있는지 세는 SQL입니다. MySQL은 json_table마다 별칭을 요구합니다.
     * MySQL 8.0 semi-join weedout이 json_table 행을 티켓 수만큼 중복 집계할 수 있어 계정 단위 distinct로 셉니다.
     */
    public static String accountsExistSql(boolean allowVerifiedRebookingParticipants) {
        String membershipCondition=allowVerifiedRebookingParticipants
                ?"((r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<?) or "
                    +"(r.ticket_status in ('CANCELLED','REFUNDED') and r.cancelled_at>=? and r.cancelled_at<? and r.hmac_key_version=?))"
                :"(r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<?)";
        return """
            with recursive selected_scopes as (
              select performance_id,ledger_version_id from json_table(?, '$[*]' columns(
                performance_id char(36) path '$.performanceId',ledger_version_id char(36) path '$.ledgerVersionId')) scope_rows
            ), lineage as (
              select s.performance_id,v.id,v.base_version_id,v.generation_no,v.revision_no
              from selected_scopes s join td_bulk_ledger_versions v on v.id=s.ledger_version_id and v.status='PUBLISHED'
              union all
              select l.performance_id,p.id,p.base_version_id,p.generation_no,p.revision_no
              from lineage l join td_bulk_ledger_versions p on p.id=l.base_version_id and p.status='PUBLISHED'
                and p.generation_no=l.generation_no and p.revision_no=l.revision_no-1
            ), ranked as (
              select l.performance_id,tv.ticket_reference_hmac,tv.account_reference_hmac,tv.ticket_status,tv.purchased_at,
                     tv.cancelled_at,tv.hmac_key_version,
                     row_number() over(partition by l.performance_id,tv.ticket_reference_hmac order by l.revision_no desc) rn
              from td_bulk_ledger_ticket_versions tv join lineage l on l.id=tv.version_id
            )
            select count(distinct expected.account_reference_hmac) from json_table(?, '$[*]' columns(account_reference_hmac char(64) path '$')) expected
            where exists(select 1 from ranked r where r.account_reference_hmac=expected.account_reference_hmac and r.rn=1
              and %s)
            """.formatted(membershipCondition);
    }

    private RelationshipImportSummary collectRelationships(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes,RunInput input) {
        String cursor=null; Set<String> seenCursors=new HashSet<>(),signals=new HashSet<>(),observations=new HashSet<>(),relationshipIds=new HashSet<>();
        int total=-1,received=0; long relationshipMemberRows=0;
        do {
            MultiEventAnalysisDto.RelationshipPage page=data.multiEventRelationshipPage(claim.dataJobId(),candidate.candidateId(),cursor);
            if(page==null||!claim.dataJobId().equals(page.jobId())||!candidate.candidateId().equals(page.candidateId())
                    ||!Objects.equals(input.ledgerDigest(),page.ledgerVersionSetDigest())||!Objects.equals(cursor,page.cursor())
                    ||page.totalCount()<0||page.totalCount()>RELATIONSHIP_TYPES.size()||(total>=0&&total!=page.totalCount())
                    ||page.records()==null||page.records().size()>MEMBER_PAGE_SIZE)
                throw new FastApiResponseContractException("Data returned an invalid multi-event relationship page envelope");
            if(total<0)total=page.totalCount();
            validatePageCursor(cursor,page.nextCursor(),total,page.records().size());
            for(var relation:page.records()) {
                validateRelationshipSummary(candidate,relation,fixedScopes);
                if(!relationshipIds.add(relation.relationshipId()))
                    throw new FastApiResponseContractException("Data returned a duplicate multi-event relationship ID");
                if(!signals.add(relation.signalType()))
                    throw new FastApiResponseContractException("Data returned a duplicate multi-event relationship signal");
                Set<UUID> performances=relation.sourceScopes().stream().map(MultiEventAnalysisDto.LedgerScope::performanceId).collect(Collectors.toSet());
                if(performances.size()<2)throw new FastApiResponseContractException("Data relationship does not span distinct performances");
                for(var scope:relation.sourceScopes()) {
                    String observation=relation.signalType()+"|"+scopeKey(scope);
                    if(!observations.add(observation))throw new FastApiResponseContractException("Data repeated a relationship source");
                    boolean supported=COCLUSTER.equals(relation.signalType())
                            ? membersPresentInScope(claim,candidate,scope,input)
                            : sharedSignalExists(claim,candidate,relation.signalType(),scope,input);
                    if(!supported)
                        throw new FastApiResponseContractException("Data relationship is not supported by its fixed ledger source");
                }
                persistRelationship(claim,candidate,relation);
                relationshipMemberRows+=relation.accountCount();
                received++;
            }
            cursor=page.nextCursor();
            if(cursor!=null&&!seenCursors.add(cursor))throw new FastApiResponseContractException("Data repeated a multi-event relationship cursor");
        } while(cursor!=null);
        if(total<0||received!=total||!relationshipSignalsConsistent(signals,candidate)||observations.size()!=candidate.verifiedRelationshipCount())
            throw new FastApiResponseContractException("Data relationship pages are incomplete or inconsistent with candidate evidence");
        return new RelationshipImportSummary(observations.size(),relationshipMemberRows);
    }

    void validateRelationshipSummary(MultiEventAnalysisDto.CandidateSummary candidate,
            MultiEventAnalysisDto.RelationshipSummary relation,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes) {
        if(candidate==null||relation==null||relation.relationshipId()==null||relation.relationshipId().isBlank()
                ||relation.relationshipId().length()>128
                ||!RELATIONSHIP_TYPES.contains(relation.signalType())
                ||relation.accountCount()!=candidate.distinctAccountCount()||relation.accountCount()<2
                ||relation.sourceScopeCount()<1||relation.sourceScopes()==null
                ||relation.sourceScopeCount()!=relation.sourceScopes().size()
                ||!sourceScopesValid(relation.sourceScopes(),fixedScopes,candidate.sourceScopes()))
            throw new FastApiResponseContractException("Data returned an invalid multi-event relationship summary");
        long performances=relation.sourceScopes().stream().map(MultiEventAnalysisDto.LedgerScope::performanceId).distinct().count();
        if(performances<2)throw new FastApiResponseContractException("Data relationship does not span distinct performances");
    }

    /**
     * 관계 유형은 연결 조건이고 availableSignals는 점수 구성 신호이므로 둘은 같지 않을 수 있습니다.
     * 강한 신호 반복 관계는 구성원이 그 신호를 실제로 공유했다는 뜻이므로 점수 구성 신호에 반드시 들어 있어야 합니다.
     */
    static boolean relationshipSignalsConsistent(Set<String> relationshipTypes,MultiEventAnalysisDto.CandidateSummary candidate) {
        if(relationshipTypes.isEmpty())return candidate.verifiedRelationshipCount()==0;
        if(!RELATIONSHIP_TYPES.containsAll(relationshipTypes))return false;
        return relationshipTypes.stream().filter(STRONG_SIGNALS::contains).allMatch(candidate.availableSignals()::contains);
    }

    /** 저장된 후보 구성원 전원이 이 회차의 고정 원장에서 분석 기간 안의 ACTIVE 티켓을 가지는지 확인합니다. */
    private boolean membersPresentInScope(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,
            MultiEventAnalysisDto.LedgerScope scope,RunInput input) {
        String sql="""
            with recursive l as (
              select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
              union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p join l on l.base_version_id=p.id
                where p.status='PUBLISHED' and p.generation_no=l.generation_no and p.revision_no=l.revision_no-1
            ), ranked as (
              select tv.ticket_reference_hmac,tv.account_reference_hmac,tv.ticket_status,tv.purchased_at,
                     row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn
              from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id
            )
            select count(distinct r.account_reference_hmac) from ranked r
            join td_multi_event_investigation_members m on m.run_id=? and m.candidate_id=? and m.account_reference_hmac=r.account_reference_hmac
            where r.rn=1 and r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<?
            """;
        Integer present=jdbc.queryForObject(sql,Integer.class,scope.ledgerVersionId().toString(),claim.id().toString(),candidate.candidateId(),
                java.sql.Timestamp.from(input.analysisStartAt().toInstant()),java.sql.Timestamp.from(input.analysisEndAt().toInstant()));
        return present!=null&&present==candidate.distinctAccountCount();
    }

    /** 점수 구성 신호마다 구성원 두 명 이상이 출처 회차 하나 이상에서 실제로 공유했는지 확인합니다. */
    private void verifyAvailableSignals(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,RunInput input) {
        for(String signal:candidate.availableSignals()) {
            if(EXP3_SCORE_VERSION.equals(input.scoreVersion())&&"REBOOK_CHAIN".equals(signal)){
                if(candidate.reasons().stream().noneMatch(reason->"REBOOK_CHAIN".equals(reason.code())))
                    throw new FastApiResponseContractException("Data rebooking signal is missing its source evidence reason");
                continue;
            }
            if(EXP3_SCORE_VERSION.equals(input.scoreVersion())&&"RESOURCE_CONTINUITY".equals(signal)){
                // E2 자격은 후보 자신의 근거가 아니라 후보 쌍의 공유 유형으로 정해지므로 모든 후보 저장 뒤 링크 단위로 재검증합니다.
                continue;
            }
            boolean shared=false;
            for(var scope:candidate.sourceScopes()) {
                if(signalSharedByMembers(claim,candidate,signal,scope,input)) { shared=true; break; }
            }
            if(!shared) throw new FastApiResponseContractException("Data candidate signal is not shared by its members in a fixed ledger source");
        }
    }

    /**
     * E2 링크를 고정 원장으로 재검증하고 자격을 통과한 방향만 저장합니다.
     * 양쪽 후보의 링크가 서로 대칭인지, 각 후보 P0가 원장의 ACTIVE 보유 회차와 같은지,
     * 공유 유형마다 두 후보 구성원 사이에 같은 HMAC 자원이 보유기간 조건 안에서 실제로 있는지 확인합니다.
     * 자원 HMAC 값은 비교에만 쓰고 저장하거나 기록하지 않습니다. 허브 제외는 Data 판정을 따릅니다.
     */
    private void verifyAndPersistResourceContinuityLinks(Claim claim,RunInput input,List<Scope> scopes,
            Map<String,MultiEventAnalysisDto.CandidateSummary> linked){
        if(linked.isEmpty())return;
        Map<String,Scope> scopeByKey=new java.util.HashMap<>();
        for(Scope scope:scopes)scopeByKey.put(scopeKey(scope),scope);
        Map<String,Set<String>> activeByCandidate=new java.util.HashMap<>();
        for(Scope scope:scopes)
            for(String candidateId:candidatesHoldingActiveTicket(claim,scope,input))
                activeByCandidate.computeIfAbsent(candidateId,key->new java.util.TreeSet<>()).add(scopeKey(scope));
        Map<String,Set<String>> p0ByCandidate=new java.util.HashMap<>();
        for(var candidate:linked.values()){
            Set<String> expected=activeByCandidate.getOrDefault(candidate.candidateId(),Set.of());
            Set<String> declared=new java.util.TreeSet<>();
            for(var scope:candidate.resourceContinuityActiveScopes())declared.add(scopeKey(scope));
            if(!expected.equals(declared))
                throw new FastApiResponseContractException("Data resource-continuity P0 scopes do not match the fixed ledger");
            p0ByCandidate.put(candidate.candidateId(),declared);
        }
        Map<String,Map<String,Set<String>>> tokenCache=new java.util.HashMap<>();
        List<Object[]> rows=new java.util.ArrayList<>();
        for(var candidate:linked.values()){
            if(candidate.resourceContinuityLinks()==null)continue;
            for(var link:candidate.resourceContinuityLinks()){
                var neighbor=linked.get(link.neighborCandidateId());
                var reverse=neighbor==null?null:neighbor.resourceContinuityLinks().stream()
                        .filter(item->candidate.candidateId().equals(item.neighborCandidateId())).findFirst().orElse(null);
                Set<String> neighborScopes=new java.util.TreeSet<>();
                for(var scope:link.neighborActiveScopes())neighborScopes.add(scopeKey(scope));
                if(reverse==null||!reverse.sharedResourceTypes().equals(link.sharedResourceTypes())
                        ||!reverse.endpointQualified().equals(link.neighborEndpointQualified())
                        ||!reverse.neighborEndpointQualified().equals(link.endpointQualified())
                        ||!neighborScopes.equals(p0ByCandidate.get(neighbor.candidateId())))
                    throw new FastApiResponseContractException("Data resource-continuity links are not symmetric");
                if(candidate.candidateId().compareTo(neighbor.candidateId())<0){
                    for(String type:link.sharedResourceTypes()){
                        Map<String,Set<String>> left=tokenCache.computeIfAbsent(candidate.candidateId()+"|"+type,
                                key->resourceTokens(claim,candidate.candidateId(),type,p0ByCandidate.get(candidate.candidateId()),scopeByKey,input));
                        Map<String,Set<String>> right=tokenCache.computeIfAbsent(neighbor.candidateId()+"|"+type,
                                key->resourceTokens(claim,neighbor.candidateId(),type,p0ByCandidate.get(neighbor.candidateId()),scopeByKey,input));
                        if(!sharedAcrossEvents(left,right))
                            throw new FastApiResponseContractException("Data resource-continuity link has no shared retained resource across events in the fixed ledger");
                    }
                }
                if(link.endpointQualified())
                    rows.add(new Object[]{claim.id().toString(),candidate.candidateId(),neighbor.candidateId(),
                            write(link.sharedResourceTypes()),link.qualificationBasis()});
            }
        }
        tx.executeWithoutResult(status->{
            requireLease(claim);
            jdbc.batchUpdate("""
                    insert into td_multi_event_investigation_resource_links(
                      run_id,source_candidate_id,target_candidate_id,resource_types_json,qualification_basis)
                    values(?,?,?,cast(? as json),?)
                    """,rows);
        });
    }

    private static String scopeKey(Scope scope){
        return scope.externalEventRef()+"|"+scope.performanceId()+"|"+scope.versionId()+"|"+scope.sourceBatchId();
    }

    /** 이 회차 고정 원장에서 분석 기간 안의 ACTIVE 티켓을 가진 구성원이 있는 후보 ID입니다(사전등록 P0). */
    private List<String> candidatesHoldingActiveTicket(Claim claim,Scope scope,RunInput input){
        return jdbc.queryForList(resourceContinuityP0Sql(),String.class,scope.versionId().toString(),claim.id().toString(),
                java.sql.Timestamp.from(input.analysisStartAt().toInstant()),java.sql.Timestamp.from(input.analysisEndAt().toInstant()));
    }

    public static String resourceContinuityP0Sql(){
        return SIGNAL_LINEAGE_SQL+"""
            select distinct m.candidate_id from ranked r
            join td_multi_event_investigation_members m on m.run_id=? and m.account_reference_hmac=r.account_reference_hmac
            where r.rn=1 and r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<?
            """;
    }

    /** 같은 자원 값이 두 후보에서 서로 다른 event 관측으로 이어지는지 확인합니다(사전등록 E2). */
    static boolean sharedAcrossEvents(Map<String,Set<String>> left,Map<String,Set<String>> right){
        for(var entry:left.entrySet()){
            Set<String> rightEvents=right.get(entry.getKey());
            if(rightEvents==null)continue;
            for(String leftEvent:entry.getValue())
                for(String rightEvent:rightEvents)
                    if(!leftEvent.equals(rightEvent))return true;
        }
        return false;
    }

    /**
     * 후보 P0 회차에서 구성원이 보유한 E2 자원 HMAC과 관측 event입니다. Data와 같은 보유기간 규칙을 적용합니다.
     * 기기는 분석 기준 시각 이전 90일 안의 관측만, 환불계좌는 승인된 보유기간 정책 안의 관측만 인정합니다.
     */
    private Map<String,Set<String>> resourceTokens(Claim claim,String candidateId,String type,Set<String> scopeKeys,
            Map<String,Scope> scopeByKey,RunInput input){
        Map<String,Set<String>> tokens=new java.util.HashMap<>();
        var asOf=java.sql.Timestamp.from(input.analysisAsOf().toInstant());
        for(String key:scopeKeys){
            Scope scope=scopeByKey.get(key);
            if(scope==null)throw new FastApiResponseContractException("Data resource-continuity scope is outside the fixed run");
            List<Object> args=new java.util.ArrayList<>(List.of(scope.versionId().toString(),scope.versionId().toString(),claim.id().toString(),candidateId,
                    java.sql.Timestamp.from(input.analysisStartAt().toInstant()),java.sql.Timestamp.from(input.analysisEndAt().toInstant()),claim.id().toString()));
            if("device_id_hash".equals(type)){
                args.add(java.sql.Timestamp.from(input.analysisAsOf().minusDays(90).toInstant()));args.add(asOf);
            }else if("refund_account_hash".equals(type)){
                args.addAll(List.of(input.tenantId().toString(),scope.eventId().toString(),input.supplierNamespace(),asOf,asOf,asOf,asOf,asOf));
            }else throw new FastApiResponseContractException("Data resource-continuity type cannot be revalidated");
            for(String token:jdbc.queryForList(resourceContinuityTokenSql(type),String.class,args.toArray()))
                tokens.computeIfAbsent(token,ignored->new HashSet<>()).add(scope.eventId().toString());
        }
        return tokens;
    }

    /** text block은 줄 끝 공백을 지우므로 필터 뒤 조건 앞 공백은 \s로 보존합니다. */
    public static String resourceContinuityTokenSql(String type){
        String select=SIGNAL_LINEAGE_SQL+"""
            select distinct s.%s from ranked r
            join td_bulk_ledger_track1_ticket_signals s on s.version_id=? and s.ticket_reference_hmac=r.ticket_reference_hmac
            join td_multi_event_investigation_members m on m.run_id=? and m.candidate_id=? and m.account_reference_hmac=r.account_reference_hmac
            where \s """;
        if("device_id_hash".equals(type))
            return select.formatted("device_hmac")+SIGNAL_FILTER_SQL+"""
                \s and s.device_hmac is not null and s.device_observed_at is not null
                  and s.device_observed_at>=? and s.device_observed_at<=?
                """;
        if("refund_account_hash".equals(type))
            return select.formatted("refund_account_hmac")+SIGNAL_FILTER_SQL+"""
                \s and s.refund_account_hmac is not null and s.refund_account_observed_at is not null
                  and exists(select 1 from td_exp3_resource_retention_policies rp
                    where rp.tenant_id=? and rp.event_id=? and rp.supplier_namespace=? and rp.resource_type='refund_account_hash'
                      and rp.effective_from<=? and (rp.effective_until is null or rp.effective_until>?)
                      and rp.approved_at<=? and rp.effective_from<=s.refund_account_observed_at
                      and (rp.effective_until is null or rp.effective_until>greatest(s.refund_account_observed_at,?))
                      and s.refund_account_observed_at>=timestampadd(DAY,-rp.retention_days,?))
                """;
        throw new IllegalArgumentException("unsupported resource type");
    }

    /** 후보 신호 공유 확인에 쓰는 고정 원장 lineage와 최신 revision 순위입니다. */
    private static final String SIGNAL_LINEAGE_SQL="""
        with recursive l as (
          select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
          union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p join l on l.base_version_id=p.id
            where p.status='PUBLISHED' and p.generation_no=l.generation_no and p.revision_no=l.revision_no-1
        ), ranked as (
          select tv.ticket_reference_hmac,tv.account_reference_hmac,tv.ticket_status,tv.purchased_at,tv.reserved_at,
                 row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn
          from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id
        )
        """;
    private static final String SIGNAL_FILTER_SQL="""
        r.rn=1 and r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<?
          and s.hmac_purpose='TRACK1_CONNECTION' and s.hmac_key_version=(select hmac_key_version from td_multi_event_investigation_runs where id=?)
        """;

    /**
     * 한 IP 시간창에 후보 구성원 두 명 이상이 같은 망 유형으로 있는지 세는 SQL입니다.
     * text block은 줄 끝 공백을 지우므로 필터 앞 공백은 \s로 보존합니다.
     */
    /** exp3 수량 증거 sidecar는 기능 설정이 켜져 있고 요청이 exp3 점수 버전일 때만 보낸다. */
    static boolean exp3QuantitySidecarApplies(boolean exp3QuantityEvidenceEnabled,String scoreVersion){
        return exp3QuantityEvidenceEnabled&&EXP3_SCORE_VERSION.equals(scoreVersion);
    }

    public static String ipWindowSignalSharedSql() {
        return ipWindowSignalSharedSql(false);
    }

    /**
     * exp3는 Data E3와 같이 예약 시각(reserved_at) 기준 600초 창 두 벌(0초, 300초 밀림)로 확인합니다.
     * 예약 시각이 없으면 구매 시각으로 대체하지 않습니다. exp2는 기존 구매 시각 단일 창을 유지합니다.
     */
    public static String ipWindowSignalSharedSql(boolean exp3) {
        String windows=exp3?"(select 0 offset_seconds union all select 300 offset_seconds)":"(select 0 offset_seconds)";
        String time=exp3?"r.reserved_at":"r.purchased_at";
        String bucket=exp3?"((timestampdiff(second,'1970-01-01 00:00:00',r.reserved_at)-w.offset_seconds) div "+IP_WINDOW_SECONDS+")"
                :IP_WINDOW_BUCKET_SQL.formatted("r.purchased_at");
        return SIGNAL_LINEAGE_SQL+"""
            select count(*) from (
              select case when count(distinct coalesce(s.ip_network_type,'UNKNOWN'))=1 then max(coalesce(s.ip_network_type,'UNKNOWN')) else 'UNKNOWN' end kind,
                     count(distinct m.account_reference_hmac) member_count
              from ranked r
              join td_bulk_ledger_track1_ticket_signals s on s.version_id=? and s.ticket_reference_hmac=r.ticket_reference_hmac
              left join td_multi_event_investigation_members m on m.run_id=? and m.candidate_id=? and m.account_reference_hmac=r.account_reference_hmac
              cross join\s"""+windows+"""
             w
              where s.ip_hmac is not null and\s"""+time+" is not null and "+SIGNAL_FILTER_SQL+"""
              group by s.ip_hmac,w.offset_seconds,"""+bucket+"""
            ) windows where kind=? and member_count>=2
            """;
    }

    private boolean signalSharedByMembers(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,String signal,
            MultiEventAnalysisDto.LedgerScope scope,RunInput input) {
        String lineage=SIGNAL_LINEAGE_SQL;
        String filter=SIGNAL_FILTER_SQL;
        Object[] args={scope.ledgerVersionId().toString(),scope.ledgerVersionId().toString(),claim.id().toString(),candidate.candidateId(),
                java.sql.Timestamp.from(input.analysisStartAt().toInstant()),java.sql.Timestamp.from(input.analysisEndAt().toInstant()),claim.id().toString()};
        if(signal.startsWith("ip_window:")) {
            String kind=signal.substring("ip_window:".length());
            if(!IP_NETWORK_TYPES.contains(kind))return false;
            // Data와 같이 한 시간창 안에서 망 유형이 하나면 그 유형, 섞이면 UNKNOWN으로 판정합니다.
            // E3(예약 시각 두 창)는 전체 exp3 단계에서만 적용합니다. E1, E1_E2는 exp2와 같은 구매 시각 창입니다.
            String sql=ipWindowSignalSharedSql(EXP3_PROJECTION_VERSION.equals(input.projectionVersion()));
            Object[] withKind=java.util.Arrays.copyOf(args,args.length+1); withKind[args.length]=kind;
            Integer count=jdbc.queryForObject(sql,Integer.class,withKind);
            return count!=null&&count>0;
        }
        String column=switch(signal){case "refund_account_hash"->"refund_account_hmac";case "phone_hash"->"phone_hmac";case "device_id_hash"->"device_hmac";
            case "address_hash"->"address_hmac";case "payment_hash"->"payment_hmac";default->null;};
        if(column==null)return false;
        String sql=lineage+"""
            select count(*) from (
              select s.%s token from ranked r
              join td_bulk_ledger_track1_ticket_signals s on s.version_id=? and s.ticket_reference_hmac=r.ticket_reference_hmac
              join td_multi_event_investigation_members m on m.run_id=? and m.candidate_id=? and m.account_reference_hmac=r.account_reference_hmac
              where s.%s is not null and %s
              group by s.%s having count(distinct r.account_reference_hmac)>=2
            ) shared
            """.formatted(column,column,filter,column);
        Integer count=jdbc.queryForObject(sql,Integer.class,args);
        return count!=null&&count>0;
    }

    private boolean sharedSignalExists(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,String signal,
            MultiEventAnalysisDto.LedgerScope scope,RunInput input) {
        String column=switch(signal){case "refund_account_hash"->"refund_account_hmac";case "phone_hash"->"phone_hmac";case "device_id_hash"->"device_hmac";case "address_hash"->"address_hmac";default->throw new FastApiResponseContractException("Unsupported multi-event relationship signal");};
        String sql="""
            with recursive l as (
              select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
              union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p join l on l.base_version_id=p.id
                where p.status='PUBLISHED' and p.generation_no=l.generation_no and p.revision_no=l.revision_no-1
            ), ranked as (
              select tv.ticket_reference_hmac,tv.account_reference_hmac,tv.ticket_status,tv.purchased_at,
                     row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn
              from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id
            )
            select count(*) from (
              select s.%s token from ranked r
              join td_bulk_ledger_track1_ticket_signals s on s.version_id=? and s.ticket_reference_hmac=r.ticket_reference_hmac
              join td_multi_event_investigation_members m on m.run_id=? and m.candidate_id=? and m.account_reference_hmac=r.account_reference_hmac
              where r.rn=1 and r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<?
                and s.%s is not null and s.hmac_purpose='TRACK1_CONNECTION' and s.hmac_key_version=(select hmac_key_version from td_multi_event_investigation_runs where id=?)
              group by s.%s having count(distinct r.account_reference_hmac)=?
            ) supported
            """.formatted(column,column,column);
        Integer count=jdbc.queryForObject(sql,Integer.class,scope.ledgerVersionId().toString(),scope.ledgerVersionId().toString(),
                claim.id().toString(),candidate.candidateId(),java.sql.Timestamp.from(input.analysisStartAt().toInstant()),
                java.sql.Timestamp.from(input.analysisEndAt().toInstant()),claim.id().toString(),candidate.distinctAccountCount());
        return count!=null&&count>0;
    }

    private void persistRelationship(Claim claim,MultiEventAnalysisDto.CandidateSummary candidate,MultiEventAnalysisDto.RelationshipSummary relation) {
        UUID relationshipId=UUID.nameUUIDFromBytes(("MEI_RELATIONSHIP|"+claim.id()+"|"+candidate.candidateId()+"|"+relation.relationshipId()).getBytes(StandardCharsets.UTF_8));
        tx.executeWithoutResult(status->{
            requireLease(claim);
            jdbc.update("insert into td_multi_event_investigation_relationships(id,run_id,candidate_id,signal_type,account_count,source_scope_count) values(?,?,?,?,?,?)",
                    relationshipId.toString(),claim.id().toString(),candidate.candidateId(),relation.signalType(),relation.accountCount(),relation.sourceScopeCount());
            for(var source:relation.sourceScopes())jdbc.update("insert into td_multi_event_investigation_relationship_sources(relationship_id,run_id,performance_id) values(?,?,?)",
                    relationshipId.toString(),claim.id().toString(),source.performanceId().toString());
            int expected=jdbc.queryForObject("select count(*) from td_multi_event_investigation_members where run_id=? and candidate_id=?",Integer.class,claim.id().toString(),candidate.candidateId());
            int inserted=jdbc.update("insert into td_multi_event_investigation_relationship_members(relationship_id,run_id,candidate_id,account_reference_hmac) select ?,run_id,candidate_id,account_reference_hmac from td_multi_event_investigation_members where run_id=? and candidate_id=?",
                    relationshipId.toString(),claim.id().toString(),candidate.candidateId());
            if(expected!=candidate.distinctAccountCount()||inserted!=expected)throw new Blocked("RESULT_RELATIONSHIP_MEMBER_COUNT_MISMATCH");
        });
    }

    private boolean sourceScopesValid(List<MultiEventAnalysisDto.LedgerScope> scopes,
            Map<String,MultiEventAnalysisDto.LedgerScope> fixedScopes,List<MultiEventAnalysisDto.LedgerScope> subset) {
        if(scopes==null||scopes.isEmpty()||scopes.size()>500)return false;
        Set<String> allowed=subset==null?fixedScopes.keySet():subset.stream().map(MultiEventInvestigationService::scopeKey).collect(Collectors.toSet());
        Set<String> found=new HashSet<>();
        for(var scope:scopes) {
            if(scope==null)return false;
            String key;
            try{key=scopeKey(scope);}catch(RuntimeException invalid){return false;}
            if(!allowed.contains(key)||!scope.equals(fixedScopes.get(key))||!found.add(key))return false;
        }
        return found.size()==scopes.size();
    }

    private static String scopeKey(MultiEventAnalysisDto.LedgerScope scope) {
        if(scope.eventId()==null||scope.performanceId()==null||scope.ledgerVersionId()==null||scope.sourceBatchId()==null)
            throw new IllegalArgumentException("Incomplete scope");
        return scope.eventId()+"|"+scope.performanceId()+"|"+scope.ledgerVersionId()+"|"+scope.sourceBatchId();
    }

    private static void validatePageCursor(String requested,String next,int total,int pageSize) {
        int offset=0;
        if(requested!=null)try{offset=Integer.parseInt(requested);}catch(NumberFormatException e){throw new FastApiResponseContractException("Data returned a non-numeric result cursor");}
        if(offset<0||pageSize<0||offset+pageSize>total||(pageSize==0&&offset<total))
            throw new FastApiResponseContractException("Data returned an incomplete result page");
        int nextOffset=offset+pageSize;
        if(next==null) {
            if(nextOffset!=total)throw new FastApiResponseContractException("Data ended a result page sequence before its declared total");
        } else {
            try{if(Integer.parseInt(next)!=nextOffset||nextOffset>=total)throw new FastApiResponseContractException("Data returned an invalid next cursor");}
            catch(NumberFormatException e){throw new FastApiResponseContractException("Data returned a non-numeric next cursor");}
        }
    }
    private MultiEventAnalysisDto.Request request(Claim claim){
        List<Scope> scopes=scopesForWorker(claim.id()); if(scopes.size()<2)throw new Blocked("FIXED_LEDGER_SCOPE_MISSING");
        RunInput input=jdbc.query("select tenant_id,ledger_version_set_digest,supplier_namespace,hmac_purpose,hmac_key_version,score_version,projection_version,analysis_as_of,analysis_start_at,analysis_end_at from td_multi_event_investigation_runs where id=? and tenant_id=?",(rs,n)->new RunInput(uuid(rs.getString(1)),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),time(rs,8),time(rs,9),time(rs,10)),claim.id().toString(),claim.tenantId().toString()).stream().findFirst().orElseThrow(()->new Blocked("RUN_MISSING"));
        List<MultiEventAnalysisDto.Ticket> tickets=new ArrayList<>();
        List<MultiEventAnalysisDto.CancelledTicket> cancelledTickets=new ArrayList<>();
        for(Scope scope:scopes){
            int remaining=MAX_JSON_TICKETS-tickets.size();
            List<MultiEventAnalysisDto.Ticket> scopedTickets=tickets(scope,input,remaining+1);
            tickets.addAll(scopedTickets);
            if(tickets.size()>MAX_JSON_TICKETS)throw new Blocked("MULTI_EVENT_TICKET_LIMIT_EXCEEDED");
            if(cancelledTicketTransferEnabled){
                int cancellationLimit=MAX_JSON_TICKETS-tickets.size()+1;
                List<MultiEventAnalysisDto.CancelledTicket> scopedCancelled=cancelledTickets(scope,input,
                        scopedTickets.size()+1L,cancellationLimit);
                cancelledTickets.addAll(scopedCancelled);
                if(tickets.size()+cancelledTickets.size()>MAX_JSON_TICKETS)
                    throw new Blocked("MULTI_EVENT_TICKET_LIMIT_EXCEEDED");
            }
        }
        if(tickets.isEmpty())throw new Blocked("NO_EFFECTIVE_TICKETS");
        return new MultiEventAnalysisDto.Request(claim.id(),claim.tenantId(),input.ledgerDigest(),input.analysisAsOf(),
                input.analysisStartAt(),input.analysisEndAt(),input.scoreVersion(),input.projectionVersion(),
                scopes.stream().map(s->new MultiEventAnalysisDto.LedgerScope(s.externalEventRef(),s.performanceId(),
                        s.versionId(),s.sourceBatchId(),s.policySnapshotId())).toList(),tickets,cancelledTickets);
    }
    private List<MultiEventAnalysisDto.CancelledTicket> cancelledTickets(Scope scope,RunInput input,long firstOrdinal,int limit){
        if(limit<1)return List.of();
        return jdbc.query(ARTIFACT_CANCELLED_TICKET_SQL,(rs,n)->cancelledTicketFromResultSet(rs,scope,input,firstOrdinal+n),
                scope.versionId().toString(),java.sql.Timestamp.from(input.analysisStartAt().toInstant()),
                java.sql.Timestamp.from(input.analysisEndAt().toInstant()),input.keyVersion(),limit);
    }
    private List<MultiEventAnalysisDto.Ticket> tickets(Scope scope,RunInput input,int limit){return jdbc.query("""
        with recursive l as (select id,base_version_id,generation_no,revision_no from td_bulk_ledger_versions where id=? and status='PUBLISHED'
          union all select p.id,p.base_version_id,p.generation_no,p.revision_no from td_bulk_ledger_versions p join l on l.base_version_id=p.id where p.status='PUBLISHED' and p.generation_no=l.generation_no and p.revision_no=l.revision_no-1),
        ranked as (select tv.*,row_number() over(partition by tv.ticket_reference_hmac order by l.revision_no desc) rn from td_bulk_ledger_ticket_versions tv join l on l.id=tv.version_id)
        select r.reservation_reference_hmac,r.account_reference_hmac,r.purchased_at,r.hmac_key_version,r.source_version,
               s.payment_hmac,s.address_hmac,s.device_hmac,s.ip_hmac,s.refund_account_hmac,s.phone_hmac,s.ip_network_type,s.hmac_purpose,s.hmac_key_version,s.source_version,
               ps.snapshot_id,ps.source_version,ps.ledger_complete_snapshot,ps.policy_verification_status,ps.quantity_data_status,ps.data_completeness_reason,ps.cancellation_handling,ps.duplicate_handling,ps.max_tickets_per_account,
               lf.effective_ticket_quantity,lf.max_tickets_per_account,lf.policy_version,
               r.seat_zone,r.seat_row,r.seat_number,r.reserved_at,r.paid_at,r.account_created_at,s.device_observed_at,
               s.refund_account_observed_at,rp.id,rp.policy_version,rp.retention_days,rp.effective_from,rp.effective_until,rp.approved_at
        from ranked r left join td_bulk_ledger_track1_ticket_signals s on s.version_id=? and s.ticket_reference_hmac=r.ticket_reference_hmac
        left join td_exp3_resource_retention_policies rp on s.refund_account_hmac is not null and s.refund_account_observed_at is not null
          and rp.tenant_id=? and rp.event_id=? and rp.supplier_namespace=?
          and rp.resource_type='refund_account_hash' and rp.effective_from<=? and (rp.effective_until is null or rp.effective_until>?)
        left join td_bulk_ledger_track1_policy_snapshots ps on ps.snapshot_id=? and ps.ledger_version_id=?
        left join td_bulk_ledger_track1_bulk_limit_findings lf on lf.job_id=ps.job_id and lf.performance_id=? and lf.account_reference_hmac=r.account_reference_hmac
        where r.rn=1 and r.ticket_status='ACTIVE' and r.purchased_at>=? and r.purchased_at<? order by r.ticket_reference_hmac limit ?
        """,(rs,n)->{
            String rowKey=rs.getString(4),rowSource=rs.getString(5),purpose=rs.getString(13),key=rs.getString(14),signalSource=rs.getString(15);String account=rs.getString(2),reservation=rs.getString(1);
            if(!input.keyVersion().equals(rowKey)||!input.keyVersion().equals(key)||!"TRACK1_CONNECTION".equals(purpose)||rowSource==null||!rowSource.equals(signalSource)||account==null||reservation==null||!account.matches("[0-9a-f]{64}")||!reservation.matches("[0-9a-f]{64}")
                    ||(rs.getString(6)==null&&rs.getString(7)==null&&rs.getString(8)==null&&rs.getString(9)==null&&rs.getString(10)==null&&rs.getString(11)==null))throw new Blocked("MULTI_EVENT_SIGNAL_OR_IDENTITY_INVALID");
            String quantityStatus="POLICY_NOT_CONFIRMED",quantityReason="POLICY_SNAPSHOT_UNAVAILABLE";
            Integer quantity=null,confirmedLimit=null;UUID quantitySnapshot=null;String policyVersion=null,quantitySourceVersion=null;
            String snapshotId=rs.getString(16),policySourceVersion=rs.getString(17),policyStatus=rs.getString(19),quantityDataStatus=rs.getString(20),cancellationHandling=rs.getString(22),duplicateHandling=rs.getString(23),snapshotPolicyVersion=rs.getString(27);
            long effectiveQuantity=rs.getLong(25);boolean quantityFound=!rs.wasNull();int policyLimit=rs.getInt(24);boolean policyLimitFound=!rs.wasNull();int findingLimit=rs.getInt(26);boolean findingLimitFound=!rs.wasNull();
            if(snapshotId!=null){
                quantitySnapshot=uuid(snapshotId);quantitySourceVersion=policySourceVersion;policyVersion=snapshotPolicyVersion;
                if(!"CONFIRMED".equals(policyStatus)) quantityReason="POLICY_NOT_CONFIRMED";
                else if(!"COMPLETE".equals(quantityDataStatus)||!rs.getBoolean(18)||"GROSS".equals(cancellationHandling)||!"DEDUPLICATED".equals(duplicateHandling)) {quantityStatus="INCOMPLETE";quantityReason=rs.getString(21)==null?"POLICY_QUANTITY_SOURCE_INCOMPLETE":rs.getString(21);}
                else if(policySourceVersion==null||!policySourceVersion.equals(rowSource)||!quantityFound||!policyLimitFound||!findingLimitFound||policyLimit!=findingLimit||snapshotPolicyVersion==null||!snapshotPolicyVersion.equals(rs.getString(27))||effectiveQuantity<1||effectiveQuantity>100||policyLimit<1||policyLimit>100) {quantityStatus="INCOMPLETE";quantityReason="POLICY_QUANTITY_SOURCE_MISMATCH";}
                else {quantityStatus="COMPLETE";quantityReason="POLICY_SNAPSHOT_AND_QUANTITY_VERIFIED";quantity=(int)effectiveQuantity;confirmedLimit=policyLimit;}
            }
            LocalDateTime purchased=rs.getObject(3,LocalDateTime.class);return new MultiEventAnalysisDto.Ticket(account,reservation,scope.externalEventRef(),scope.performanceId(),scope.versionId(),n+1L,input.supplierNamespace(),purpose,key,purchased==null?null:purchased.atOffset(ZoneOffset.UTC),quantity,confirmedLimit,quantitySnapshot,policyVersion,quantitySourceVersion,rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11),rs.getString(12),quantityStatus,quantityReason,rowSource,rs.getString(28),rs.getString(29),rs.getString(30),nullableTime(rs,31),nullableTime(rs,32),nullableTime(rs,33),nullableTime(rs,34),nullableTime(rs,35),rs.getString(36)==null?null:uuid(rs.getString(36)),rs.getString(37),nullableInteger(rs,38),nullableTime(rs,39),nullableTime(rs,40),nullableTime(rs,41));
        },scope.versionId().toString(),input.tenantId().toString(),scope.eventId().toString(),input.supplierNamespace(),java.sql.Timestamp.from(input.analysisAsOf().toInstant()),java.sql.Timestamp.from(input.analysisAsOf().toInstant()),scope.policySnapshotId()==null?null:scope.policySnapshotId().toString(),scope.versionId().toString(),scope.performanceId().toString(),java.sql.Timestamp.from(input.analysisStartAt().toInstant()),java.sql.Timestamp.from(input.analysisEndAt().toInstant()),limit);}
    private void complete(Claim claim,MultiEventAnalysisDto.Response response){
        requireLease(claim);
        jdbc.update("delete from td_multi_event_investigation_relationship_sources where run_id=?",claim.id().toString());
        jdbc.update("delete from td_multi_event_investigation_relationship_members where run_id=?",claim.id().toString());
        jdbc.update("delete from td_multi_event_investigation_relationships where run_id=?",claim.id().toString());
        jdbc.update("delete from td_multi_event_investigation_member_reasons where run_id=?",claim.id().toString());
        jdbc.update("delete from td_multi_event_investigation_members where run_id=?",claim.id().toString());
        jdbc.update("delete from td_multi_event_investigation_resource_links where run_id=?",claim.id().toString());
        jdbc.update("delete from td_multi_event_investigation_candidates where run_id=?",claim.id().toString());
        for(var candidate:response.candidates()){
            validateReasonSummary(candidate.reasons(),candidate.distinctAccountCount(),candidate.distinctPerformanceCount(),candidate.sourceScopes(),candidate.availableSignals());
            String breakdown=write(candidate.scoreBreakdown()),available=write(candidate.availableSignals()),excluded=write(candidate.excludedSignals()),unavailable=write(candidate.unavailableSignals()),normal=write(candidate.normalSharingPossibilities()),reasons=write(candidate.reasons());
            Double baseline=baselineMaxScore(claim.id(),candidate.memberAccountIds(),candidate.sourceScopes());
            jdbc.update("""
                    insert into td_multi_event_investigation_candidates(
                      run_id,candidate_id,priority_band,investigation_score,baseline_max_score,distinct_account_count,
                      distinct_event_count,distinct_performance_count,verified_relationship_count,family_id,
                      parent_candidate_id,child_count,family_score,reasons_json,score_breakdown_json,available_signals_json,
                      excluded_signals_json,unavailable_signals_json,normal_sharing_json)
                    values(?,?,?,?,?,?,?,?,?,?,?,?,?,cast(? as json),cast(? as json),cast(? as json),cast(? as json),cast(? as json),cast(? as json))
                    """,claim.id().toString(),candidate.candidateId(),candidate.priorityBand(),candidate.scoreBreakdown().score(),baseline,
                    candidate.distinctAccountCount(),candidate.distinctEventCount(),candidate.distinctPerformanceCount(),candidate.verifiedRelationshipCount(),
                    candidate.familyId(),candidate.parentCandidateId(),candidate.childCount(),candidate.familyScore(),reasons,breakdown,available,excluded,unavailable,normal);
            for(String account:candidate.memberAccountIds())
                jdbc.update("insert into td_multi_event_investigation_members(run_id,candidate_id,account_reference_hmac) values(?,?,?)",claim.id().toString(),candidate.candidateId(),account);
            validateAndPersistMemberReasons(claim.id(),candidate.candidateId(),candidate.memberAccountIds(),candidate.memberReasons(),candidate.reasons(),candidate.sourceScopes());
            for(var relation:candidate.relationships()){
                UUID relationship=UUID.randomUUID();
                jdbc.update("insert into td_multi_event_investigation_relationships(id,run_id,candidate_id,signal_type,account_count,source_scope_count) values(?,?,?,?,?,?)",relationship.toString(),claim.id().toString(),candidate.candidateId(),relation.signalType(),relation.accountIds().size(),relation.sourceScopes().size());
                for(String account:relation.accountIds())jdbc.update("insert into td_multi_event_investigation_relationship_members(relationship_id,run_id,candidate_id,account_reference_hmac) values(?,?,?,?)",relationship.toString(),claim.id().toString(),candidate.candidateId(),account);
                for(var source:relation.sourceScopes())jdbc.update("insert into td_multi_event_investigation_relationship_sources(relationship_id,run_id,performance_id) values(?,?,?)",relationship.toString(),claim.id().toString(),source.performanceId().toString());
            }
        }
        validateStoredFamilyMetadata(claim.id(),response.candidates().size());
        int updated=jdbc.update("update td_multi_event_investigation_runs set status='COMPLETED',failure_code=null,analysis_algorithm_version=?,lease_owner=null,lease_until=null,completed_at=utc_timestamp(6),updated_at=utc_timestamp(6),row_version=row_version+1 where id=? and status='RUNNING' and fence_token=? and lease_owner=?",response.algorithmVersion(),claim.id().toString(),claim.fence(),owner(claim));
        if(updated!=1)throw new Blocked("RUN_LEASE_LOST");
    }
    private void finish(Claim claim,String status,String code){tx.executeWithoutResult(x->{int updated=jdbc.update("update td_multi_event_investigation_runs set status=case when ?='RETRYABLE' and attempt_count<3 then 'RETRYABLE' when ?='RETRYABLE' then 'FAILED' else ? end,failure_code=?,lease_owner=null,lease_until=null,updated_at=utc_timestamp(6),row_version=row_version+1 where id=? and status='RUNNING' and fence_token=? and lease_owner=?",status,status,status,code,claim.id().toString(),claim.fence(),owner(claim));if(updated!=1)throw new Blocked("RUN_LEASE_LOST");});}
    private void requireLease(Claim claim){Integer count=jdbc.queryForObject("select count(*) from td_multi_event_investigation_runs where id=? and status='RUNNING' and fence_token=? and lease_owner=?",Integer.class,claim.id().toString(),claim.fence(),owner(claim));if(count==null||count!=1)throw new Blocked("RUN_LEASE_LOST");}
    Double baselineMaxScore(UUID runId,List<String> memberAccountIds,List<MultiEventAnalysisDto.LedgerScope> sourceScopes){List<String> versions=sourceScopes.stream().map(scope->scope.ledgerVersionId().toString()).distinct().toList();if(versions.isEmpty()||memberAccountIds==null||memberAccountIds.isEmpty())return null;String marks=String.join(",",java.util.Collections.nCopies(versions.size(),"?"));List<Object> args=new ArrayList<>();args.add(write(memberAccountIds));args.addAll(versions);args.add(memberAccountIds.size());args.add(runId.toString());args.add(runId.toString());args.add(memberAccountIds.size());String sql="select max(exact_cluster.risk_score) from (select c.risk_score from td_bulk_ledger_track1_bulk_jobs j join td_bulk_ledger_track1_bulk_clusters c on c.job_id=j.id join td_bulk_ledger_track1_bulk_members m on m.job_id=c.job_id and m.cluster_id=c.cluster_id join json_table(?, '$[*]' columns(account_reference_hmac char(64) path '$')) expected on expected.account_reference_hmac=m.account_reference_hmac where j.ledger_version_id in ("+marks+") and j.status='COMPLETED' and j.algorithm_version like '%score-v2-exp1' and c.member_count=? and j.tenant_id=(select r.tenant_id from td_multi_event_investigation_runs r where r.id=?) and j.hmac_key_version=(select r.hmac_key_version from td_multi_event_investigation_runs r where r.id=?) group by j.id,c.cluster_id,c.risk_score having count(distinct m.account_reference_hmac)=?) exact_cluster";
        return jdbc.query(sql,rs->rs.next()?rs.getObject(1,Double.class):null,args.toArray());}
    private Double baselineMaxScore(UUID runId,String candidateId,int memberCount,List<MultiEventAnalysisDto.LedgerScope> sourceScopes){
        List<String> versions=sourceScopes.stream().map(scope->scope.ledgerVersionId().toString()).distinct().toList();
        if(versions.isEmpty()||candidateId==null||memberCount<2)return null;
        String marks=String.join(",",java.util.Collections.nCopies(versions.size(),"?"));
        List<Object> args=new ArrayList<>();
        args.add(runId.toString());args.add(candidateId);args.addAll(versions);args.add(memberCount);args.add(runId.toString());args.add(runId.toString());args.add(memberCount);
        String sql="select max(exact_cluster.risk_score) from (select c.risk_score from td_bulk_ledger_track1_bulk_jobs j join td_bulk_ledger_track1_bulk_clusters c on c.job_id=j.id join td_bulk_ledger_track1_bulk_members m on m.job_id=c.job_id and m.cluster_id=c.cluster_id join td_multi_event_investigation_members expected on expected.run_id=? and expected.candidate_id=? and expected.account_reference_hmac=m.account_reference_hmac where j.ledger_version_id in ("+marks+") and j.status='COMPLETED' and j.algorithm_version like '%score-v2-exp1' and c.member_count=? and j.tenant_id=(select r.tenant_id from td_multi_event_investigation_runs r where r.id=?) and j.hmac_key_version=(select r.hmac_key_version from td_multi_event_investigation_runs r where r.id=?) group by j.id,c.cluster_id,c.risk_score having count(distinct m.account_reference_hmac)=?) exact_cluster";
        return jdbc.query(sql,rs->rs.next()?rs.getObject(1,Double.class):null,args.toArray());
    }
    private String write(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new Blocked("RESULT_SERIALIZATION_FAILED");}}
    private static String owner(Claim claim){return "mei-"+claim.id();}
    private static void validPage(int page,int size){if(page<0||size<1||size>100)throw invalid();}
    private static <T> Page<T> page(List<T> rows,int page,int size){boolean next=rows.size()>size;if(next)rows=rows.subList(0,size);return new Page<>(rows,page,size,next);}
    private static UUID uuid(String value){return UUID.fromString(value);} static OffsetDateTime time(java.sql.ResultSet rs,int index)throws java.sql.SQLException{return rs.getObject(index,LocalDateTime.class).atOffset(ZoneOffset.UTC);}static OffsetDateTime nullableTime(java.sql.ResultSet rs,int index)throws java.sql.SQLException{LocalDateTime value=rs.getObject(index,LocalDateTime.class);return value==null?null:value.atOffset(ZoneOffset.UTC);}private static Integer nullableInteger(java.sql.ResultSet rs,int index)throws java.sql.SQLException{int value=rs.getInt(index);return rs.wasNull()?null:value;}
    private static Long nullableLong(java.sql.ResultSet rs,int index)throws java.sql.SQLException{long value=rs.getLong(index);return rs.wasNull()?null:value;}
    private static CaseApiException invalid(){return new CaseApiException(HttpStatus.BAD_REQUEST,"INVALID_MULTI_EVENT_INVESTIGATION_REQUEST");} private static CaseApiException incomplete(String code){return new CaseApiException(HttpStatus.CONFLICT,code);}private static CaseApiException notFound(){return new CaseApiException(HttpStatus.NOT_FOUND,"RESOURCE_NOT_FOUND");}
    public record PerformanceSelection(UUID eventId,List<UUID> performanceIds){}
    /** featureStage와 analysisAsOf는 격리 평가 환경에서만 쓰는 선택값입니다. */
    public record CreateRequest(List<UUID> eventIds,List<PerformanceSelection> performanceSelections,OffsetDateTime analysisStartAt,OffsetDateTime analysisEndAt,String scoreVersion,
                                String featureStage,OffsetDateTime analysisAsOf){
        public CreateRequest(List<UUID> eventIds,List<PerformanceSelection> performanceSelections,OffsetDateTime analysisStartAt,OffsetDateTime analysisEndAt){
            this(eventIds,performanceSelections,analysisStartAt,analysisEndAt,null,null,null);
        }
        public CreateRequest(List<UUID> eventIds,List<PerformanceSelection> performanceSelections,OffsetDateTime analysisStartAt,OffsetDateTime analysisEndAt,String scoreVersion){
            this(eventIds,performanceSelections,analysisStartAt,analysisEndAt,scoreVersion,null,null);
        }
    }

    /** 시험과 격리 평가 설정에서만 평가 전용 선택값을 켭니다. */
    void enableEvaluationOptionsForTest(boolean value){this.evaluationOptionsEnabled=value;}
    public record ModelOption(String scoreVersion,String projectionVersion,boolean enabled,String disabledReason){}
    public record Accepted(UUID runId,boolean existing,String status){}
    public record Run(UUID id,String status,String failureCode,String ledgerVersionSetDigest,String scoreVersion,String projectionVersion,String algorithmVersion,OffsetDateTime analysisAsOf,OffsetDateTime analysisStartAt,OffsetDateTime analysisEndAt,OffsetDateTime createdAt,OffsetDateTime updatedAt,OffsetDateTime completedAt){}
    public record Scope(UUID eventId,UUID performanceId,UUID versionId,String externalEventRef,String sourceBatchId,String supplierNamespace,UUID policySnapshotId){}
    record IdentityContract(String purpose,String keyVersion){}
    private record VersionIdentity(UUID versionId,String purpose,String keyVersion){}
    private record Existing(UUID id,String requestDigest,String status){}
    private record ArtifactWriteResult(long recordCount,int cancelledTicketRecordCount){}
    private record Exp3ScopeMetadata(OffsetDateTime ledgerSourceAsOf,OffsetDateTime policySourceAsOf,
            String policySourceVersion,boolean ledgerCompleteSnapshot,String policyVerificationStatus,
            String quantityDataStatus,String cancellationHandling,String duplicateHandling,UUID policySnapshotId,
            String policyVersion,Integer confirmedPurchaseLimit){}
    private record Exp3SourceVersionSummary(int distinctCount,String firstSourceVersion,long missingSourceCount){}
    private record Exp3EventCount(int totalCount,int validCount,int invalidCount,int missingTimeCount){}
    private record Exp3ArtifactStored(String artifactId,String objectVersion,String sha256,long recordCount){}
    private record CandidateBudget(int memberCount,long relationshipMemberRows){}
    private record RelationshipImportSummary(int observations,long memberRows){}
    record Claim(UUID id,UUID tenantId,long fence,String priorStatus,UUID dataJobId,String artifactId,
                         String objectVersion,String artifactSha256,Long artifactRecordCount,
                         int artifactCancelledTicketCount,int attemptCount){}
    private record RunInput(UUID tenantId,String ledgerDigest,String supplierNamespace,String purpose,String keyVersion,String scoreVersion,String projectionVersion,OffsetDateTime analysisAsOf,OffsetDateTime analysisStartAt,OffsetDateTime analysisEndAt){}
    private static final class Blocked extends RuntimeException{private final String code;private Blocked(String code){this.code=code;}}
    public record ScopeView(UUID eventId,UUID performanceId,UUID ledgerVersionId,String eventReference,String sourceBatchId){}
    private record FamilyKey(String familyId,double familyScore){}
    private record FamilyRow(String candidateId,int memberCount,double score,String familyId,String parentCandidateId,int childCount,Double familyScore){}
    public record Candidate(String candidateId,String priorityBand,double investigationScore,Double baselineMaxScore,
            int distinctAccountCount,int distinctEventCount,int distinctPerformanceCount,int verifiedRelationshipCount,
            String scoreBreakdown,String availableSignals,String excludedSignals,String unavailableSignals,String normalSharingPossibilities,
            String familyId,String parentCandidateId,int childCount,Double familyScore,List<MultiEventAnalysisDto.EvidenceReason> reasons){}
    public record CandidateFamily(String familyId,double familyScore,List<Candidate> candidates){}
    public record Member(String memberId){}
    public record Relationship(UUID relationshipId,String signalType,int accountCount,int sourceScopeCount,List<String> memberIds,boolean membersTruncated,List<ScopeView> sourceScopes){}
    public record Page<T>(List<T> items,int page,int pageSize,boolean hasNext){}
}
