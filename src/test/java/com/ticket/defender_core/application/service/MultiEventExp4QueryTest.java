package com.ticket.defender_core.application.service;

import com.ticket.defender_core.adapter.out.api.FastApiAdapter;
import com.ticket.defender_core.adapter.out.api.dto.Exp4ReviewDto;
import com.ticket.defender_core.adapter.out.api.dto.MultiEventAnalysisDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.json.JsonMapper;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MultiEventExp4QueryTest {
    private final UUID tenant=UUID.randomUUID(), event=UUID.randomUUID(), run=UUID.randomUUID(), job=UUID.randomUUID();
    private final String digest="d".repeat(64), review="review-"+"a".repeat(64), source="multi-"+"b".repeat(64);
    private final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    private final CandidatePipelineAccess access=mock(CandidatePipelineAccess.class);
    private final FastApiAdapter data=mock(FastApiAdapter.class);
    private MultiEventInvestigationService service;
    private Exp4ReviewDto.Binding binding;
    @BeforeEach void setup() throws Exception {
        service=spy(new MultiEventInvestigationService(jdbc,mock(TransactionTemplate.class),access,data,true,"supplier-a"));
        doReturn(storedRun("COMPLETED",MultiEventInvestigationService.EXP3_SCORE_VERSION)).when(service).get(event,run);
        when(access.event(event,MultiEventInvestigationService.ROLES)).thenReturn(new CandidatePipelineAccess.Scope(tenant,event,UUID.randomUUID(),null));
        binding=new Exp4ReviewDto.Binding(tenant,"supplier-a",digest,"key-v1");
        when(jdbc.queryForObject(contains("select data_job_id"),any(RowMapper.class),eq(run.toString()),eq(tenant.toString())))
            .thenAnswer(invocation->{
                ResultSet rs=mock(ResultSet.class);
                when(rs.getString(1)).thenReturn(job.toString());when(rs.getString(2)).thenReturn(tenant.toString());
                when(rs.getString(3)).thenReturn("supplier-a");when(rs.getString(4)).thenReturn(digest);when(rs.getString(5)).thenReturn("key-v1");
                return ((RowMapper<?>)invocation.getArgument(1)).mapRow(rs,0);
            });
    }
    private MultiEventInvestigationService.Run storedRun(String status,String version) {
        var now=OffsetDateTime.parse("2026-12-01T00:00:00Z");
        return new MultiEventInvestigationService.Run(run,status,null,digest,version,MultiEventInvestigationService.EXP3_PROJECTION_VERSION,
                "gds-2.6.6",now,now.minusDays(1),now,now,now,now);
    }
    private Exp4ReviewDto.ReviewUnit unit(int rank,String id,double score) {
        return new Exp4ReviewDto.ReviewUnit(rank,id,score,.6,"HIGH",source,List.of(source),List.of(new Exp4ReviewDto.SourceScore(source,.6)),
                "SINGLE_CANDIDATE_REVIEW_SCOPE",Exp4ReviewDto.SCORE_MEANING,Exp4ReviewDto.SCORE_VERSION,Exp4ReviewDto.BAND_MEANING,
                new Exp4ReviewDto.Breakdown(.6,0.0,2,0,0,0,0,0,2,0,"UNAVAILABLE"));
    }
    private Exp4ReviewDto.ReviewPage page(UUID returnedJob,String returnedDigest,String next,List<Exp4ReviewDto.ReviewUnit> records) {
        return new Exp4ReviewDto.ReviewPage(returnedJob,returnedDigest,Exp4ReviewDto.SCORE_VERSION,Exp4ReviewDto.GROUPING_VERSION,"7",next,9,records);
    }
    @Test void preservesDataOrderRankEvidenceAndInheritedBandWithoutRescoring() {
        var records=List.of(unit(8,review,.3),unit(9,"review-"+"b".repeat(64),.3));
        when(data.exp4ReviewUnits(job,binding,"7",2)).thenReturn(page(job,digest,null,records));
        var result=service.exp4ReviewUnits(event,run,"7",2);
        assertThat(result.records()).isSameAs(records);
        assertThat(result.cursor()).isEqualTo("7");assertThat(result.runId()).isEqualTo(run);
        assertThat(result.records().getFirst().priorityBand()).isEqualTo("HIGH");
        verify(service).get(event,run);verify(data).exp4ReviewUnits(job,binding,"7",2);
    }
    @Test void membersNeverExposeInternalAccountHmacAndRemainStable() throws Exception {
        String hmac="c".repeat(64);
        when(data.exp4Members(job,review,binding,null,100)).thenReturn(new Exp4ReviewDto.InternalMemberPage(job,digest,
                Exp4ReviewDto.SCORE_VERSION,Exp4ReviewDto.GROUPING_VERSION,null,null,1,review,List.of(hmac)));
        var result=service.exp4Members(event,run,review,null,100);
        String json=JsonMapper.builder().build().writeValueAsString(result);
        assertThat(json).doesNotContain(hmac,"accountHmac");
        assertThat(result.records().getFirst().memberId()).matches("[a-f0-9]{24}");
        assertThat(service.exp4Members(event,run,review,null,100).records()).isEqualTo(result.records());
    }
    @Test void sourceSummariesAreReturnedInOriginalOrder() throws Exception {
        var mapper=JsonMapper.builder().build();
        var original=mapper.readValue("{\"candidateId\":\""+source+"\",\"scoreVersion\":\"score-v3-exp3-continuity\",\"distinctAccountCount\":2,\"distinctEventCount\":1,\"distinctPerformanceCount\":2,\"verifiedRelationshipCount\":1,\"childCount\":0}",MultiEventAnalysisDto.CandidateSummary.class);
        var records=List.of(original);
        when(data.exp4Sources(job,review,binding,null,100)).thenReturn(new Exp4ReviewDto.SourcePage(job,digest,
                Exp4ReviewDto.SCORE_VERSION,Exp4ReviewDto.GROUPING_VERSION,null,null,1,review,records));
        assertThat(service.exp4Sources(event,run,review,null,100).records()).isSameAs(records);
    }
    @Test void authorizationDenialStopsBeforeReadingContextOrCallingData() {
        doThrow(new CaseApiException(HttpStatus.NOT_FOUND,"RESOURCE_NOT_FOUND")).when(service).get(event,run);
        assertThatThrownBy(()->service.exp4ReviewUnits(event,run,null,100)).isInstanceOf(CaseApiException.class);
        verifyNoInteractions(data,jdbc);
    }
    @Test void incompleteAndNonExp3RunsNeverCallData() {
        doReturn(storedRun("RUNNING",MultiEventInvestigationService.EXP3_SCORE_VERSION)).when(service).get(event,run);
        assertThatThrownBy(()->service.exp4ReviewUnits(event,run,null,100)).hasMessage("MULTI_EVENT_RESULTS_NOT_AVAILABLE");
        doReturn(storedRun("COMPLETED",MultiEventInvestigationService.SCORE_VERSION)).when(service).get(event,run);
        assertThatThrownBy(()->service.exp4ReviewUnits(event,run,null,100)).hasMessage("EXP4_REQUIRES_FULL_EXP3");
        verifyNoInteractions(data);
    }
    @Test void mismatchedJobDigestAndCursorAreContractFailures() {
        for(var bad:List.of(page(UUID.randomUUID(),digest,null,List.of(unit(8,review,.3),unit(9,"review-"+"b".repeat(64),.3))),
                page(job,"e".repeat(64),null,List.of(unit(8,review,.3),unit(9,"review-"+"b".repeat(64),.3))),
                page(job,digest,"8",List.of(unit(8,review,.3),unit(9,"review-"+"b".repeat(64),.3))))) {
            when(data.exp4ReviewUnits(job,binding,"7",2)).thenReturn(bad);
            assertThatThrownBy(()->service.exp4ReviewUnits(event,run,"7",2)).hasMessage("EXP4_DATA_CONTRACT_INVALID");
        }
    }
    @Test void wrongReviewAndMalformedHmacAreRejected() {
        for(String id:List.of("review-"+"f".repeat(64),review)) {
            when(data.exp4Members(job,review,binding,null,100)).thenReturn(new Exp4ReviewDto.InternalMemberPage(job,digest,
                Exp4ReviewDto.SCORE_VERSION,Exp4ReviewDto.GROUPING_VERSION,null,null,1,id,List.of("not-an-account-hmac")));
            assertThatThrownBy(()->service.exp4Members(event,run,review,null,100)).hasMessage("EXP4_DATA_CONTRACT_INVALID");
        }
    }
    @Test void dataErrorsAndEmptyBodyNeverBecomeEmptySuccess() {
        when(data.exp4ReviewUnits(job,binding,null,100)).thenThrow(new ResourceAccessException("synthetic transport failure"));
        assertThatThrownBy(()->service.exp4ReviewUnits(event,run,null,100)).hasMessage("EXP4_DATA_UNAVAILABLE");
        when(data.exp4Sources(job,review,binding,null,100)).thenThrow(HttpClientErrorException.create(HttpStatus.UNPROCESSABLE_ENTITY,"synthetic",null,new byte[0],null));
        assertThatThrownBy(()->service.exp4Sources(event,run,review,null,100)).hasMessage("EXP4_DATA_REJECTED");
        when(data.exp4Members(job,review,binding,null,100)).thenReturn(null);
        assertThatThrownBy(()->service.exp4Members(event,run,review,null,100)).hasMessage("EXP4_DATA_CONTRACT_INVALID");
    }
    @Test void invalidPaginationAndReviewIdNeverReachData() {
        assertThatThrownBy(()->service.exp4ReviewUnits(event,run,"-1",100)).isInstanceOf(CaseApiException.class);
        assertThatThrownBy(()->service.exp4ReviewUnits(event,run,null,501)).isInstanceOf(CaseApiException.class);
        assertThatThrownBy(()->service.exp4Members(event,run,"multi-invalid",null,100)).isInstanceOf(CaseApiException.class);
        verifyNoInteractions(data);
    }
}
