package com.ticket.defender_core.adapter.in.web;

import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** 화면이 percent-encoding으로 보낸 조사 사유 헤더를 UTF-8로 복원하는지 확인합니다. */
class InvestigationTargetReasonHeaderTest {
    @Test
    void decodesPercentEncodedKoreanReason() {
        String reason = "합성 후보 조사 사유 1+1";
        // encodeURIComponent와 같이 공백은 %20, 더하기는 %2B로 보낸 값입니다.
        String header = URLEncoder.encode(reason, StandardCharsets.UTF_8).replace("+", "%20");

        assertThat(header).matches("[\\x21-\\x7e]+");
        assertThat(InvestigationTargetController.headerReason(header)).isEqualTo(reason);
    }

    @Test
    void keepsPlainAsciiReasonIncludingPlusSign() {
        assertThat(InvestigationTargetController.headerReason("synthetic review 1+1")).isEqualTo("synthetic review 1+1");
    }

    @Test
    void rejectsMalformedEncodingAsMissingReason() {
        assertThat(InvestigationTargetController.headerReason("%E0%A4%A")).isNull();
        assertThat(InvestigationTargetController.headerReason(null)).isNull();
    }
}
