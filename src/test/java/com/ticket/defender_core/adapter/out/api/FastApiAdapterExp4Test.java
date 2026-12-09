package com.ticket.defender_core.adapter.out.api;

import com.ticket.defender_core.adapter.out.api.dto.Exp4ReviewDto;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class FastApiAdapterExp4Test {
    private final UUID job=UUID.randomUUID(), tenant=UUID.randomUUID();
    private final String review="review-"+"a".repeat(64), digest="d".repeat(64);
    private final RestClient.Builder builder=RestClient.builder();
    private final MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();
    private final FastApiAdapter adapter=new FastApiAdapter(builder.build());
    private final String secret="synthetic-test-"+UUID.randomUUID()+UUID.randomUUID();
    private final Exp4ReviewDto.Binding binding=new Exp4ReviewDto.Binding(tenant,"supplier-a",digest,"key-v1");
    private void configure() {
        ReflectionTestUtils.setField(adapter,"fastApiUrl","https://fastapi.test");
        ReflectionTestUtils.setField(adapter,"track1InternalSharedSecret",secret);
    }
    private String url(String suffix) {
        return "https://fastapi.test/api/v2/multi-event/jobs/"+job+"/exp4/review-units"+suffix
            +"?tenantId="+tenant+"&supplierNamespace=supplier-a&ledgerVersionSetDigest="+digest+"&hmacKeyVersion=key-v1&limit=2&cursor=7";
    }
    private String page() {
        return "{\"jobId\":\""+job+"\",\"ledgerVersionSetDigest\":\""+digest+"\",\"scoreVersion\":\""+Exp4ReviewDto.SCORE_VERSION
            +"\",\"groupingVersion\":\""+Exp4ReviewDto.GROUPING_VERSION+"\",\"cursor\":\"7\",\"nextCursor\":null,\"totalCount\":7,\"records\":[]}";
    }
    @Test void threeGetsKeepServerBindingCursorLimitAndInternalAuth() {
        configure();
        for(String suffix:new String[]{"","/"+review+"/members","/"+review+"/sources"}) {
            server.expect(requestTo(url(suffix))).andExpect(method(HttpMethod.GET))
                .andExpect(header("X-TD-Track1-Key",secret)).andRespond(withSuccess(page(),MediaType.APPLICATION_JSON));
        }
        assertThat(adapter.exp4ReviewUnits(job,binding,"7",2).cursor()).isEqualTo("7");
        assertThat(adapter.exp4Members(job,review,binding,"7",2).jobId()).isEqualTo(job);
        assertThat(adapter.exp4Sources(job,review,binding,"7",2).jobId()).isEqualTo(job);
        server.verify();
    }
    @Test void dataFailureIsNotAnEmptySuccess() {
        configure();
        server.expect(requestTo(url(""))).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(()->adapter.exp4ReviewUnits(job,binding,"7",2)).isInstanceOf(RestClientResponseException.class);
        server.verify();
    }
    @Test void unsafeReviewIdAndInvalidPaginationNeverReachHttp() {
        configure();
        assertThatThrownBy(()->adapter.exp4Members(job,"../other",binding,"7",2)).isInstanceOf(FastApiResponseContractException.class);
        assertThatThrownBy(()->adapter.exp4ReviewUnits(job,binding,"-1",2)).isInstanceOf(FastApiResponseContractException.class);
        assertThatThrownBy(()->adapter.exp4ReviewUnits(job,binding,null,501)).isInstanceOf(FastApiResponseContractException.class);
        server.verify();
    }
    @Test void missingSecretRejectsBeforeHttp() {
        ReflectionTestUtils.setField(adapter,"fastApiUrl","https://fastapi.test");
        assertThatThrownBy(()->adapter.exp4ReviewUnits(job,binding,null,2)).isInstanceOf(FastApiAuthenticationConfigurationException.class);
        server.verify();
    }
}
