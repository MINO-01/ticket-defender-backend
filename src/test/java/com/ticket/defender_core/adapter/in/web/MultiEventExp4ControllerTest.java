package com.ticket.defender_core.adapter.in.web;

import com.ticket.defender_core.adapter.out.api.dto.Exp4ReviewDto;
import com.ticket.defender_core.application.service.CaseApiException;
import com.ticket.defender_core.application.service.MultiEventInvestigationService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.List;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MultiEventExp4ControllerTest {
    @Test void exposesCursorApiWithNoStoreAndWithoutInternalIdentifiers() throws Exception {
        var service=mock(MultiEventInvestigationService.class);
        var event=UUID.randomUUID();var run=UUID.randomUUID();String review="review-"+"a".repeat(64);
        var page=new Exp4ReviewDto.Page<Exp4ReviewDto.ReviewUnit>(run,"d".repeat(64),Exp4ReviewDto.SCORE_VERSION,Exp4ReviewDto.GROUPING_VERSION,"7",null,7,null,List.of());
        when(service.exp4ReviewUnits(event,run,"7",2)).thenReturn(page);
        when(service.exp4Members(event,run,review,null,100)).thenReturn(new Exp4ReviewDto.Page<>(run,"d".repeat(64),Exp4ReviewDto.SCORE_VERSION,
                Exp4ReviewDto.GROUPING_VERSION,null,null,1,review,List.of(new Exp4ReviewDto.Member("c".repeat(24)))));
        when(service.exp4Sources(event,run,review,null,100)).thenReturn(new Exp4ReviewDto.Page<>(run,"d".repeat(64),Exp4ReviewDto.SCORE_VERSION,
                Exp4ReviewDto.GROUPING_VERSION,null,null,0,review,List.of()));
        var mvc=MockMvcBuilders.standaloneSetup(new MultiEventInvestigationController(service)).setControllerAdvice(new CaseErrorHandler()).build();
        String path="/api/v1/admin/multi-event-investigations/events/"+event+"/"+run+"/exp4/review-units";
        mvc.perform(get(path).param("cursor","7").param("limit","2").param("tenantId",UUID.randomUUID().toString()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.cursor").value("7")).andExpect(jsonPath("$.jobId").doesNotExist());
        mvc.perform(get(path+"/"+review+"/members")).andExpect(status().isOk())
                .andExpect(jsonPath("$.records[0].memberId").value("c".repeat(24))).andExpect(jsonPath("$.records[0].accountHmac").doesNotExist());
        mvc.perform(get(path+"/"+review+"/sources")).andExpect(status().isOk());
        verify(service).exp4ReviewUnits(event,run,"7",2);
    }
    @Test void scopeAndDataFailuresKeepTheirStatusAndDoNotReturnSuccess() throws Exception {
        var service=mock(MultiEventInvestigationService.class);
        when(service.exp4ReviewUnits(any(),any(),any(),anyInt())).thenThrow(new CaseApiException(HttpStatus.NOT_FOUND,"RESOURCE_NOT_FOUND"));
        when(service.exp4Members(any(),any(),anyString(),any(),anyInt())).thenThrow(new CaseApiException(HttpStatus.SERVICE_UNAVAILABLE,"EXP4_DATA_UNAVAILABLE"));
        var mvc=MockMvcBuilders.standaloneSetup(new MultiEventInvestigationController(service)).setControllerAdvice(new CaseErrorHandler()).build();
        String path="/api/v1/admin/multi-event-investigations/events/"+UUID.randomUUID()+"/"+UUID.randomUUID()+"/exp4/review-units";
        mvc.perform(get(path)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        mvc.perform(get(path+"/review-"+"a".repeat(64)+"/members")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("EXP4_DATA_UNAVAILABLE"));
    }
}
