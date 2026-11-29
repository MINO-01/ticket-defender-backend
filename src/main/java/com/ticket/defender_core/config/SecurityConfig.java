package com.ticket.defender_core.config;

import com.ticket.defender_core.security.JwtDecoderFactory;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;

@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {

    @Bean("adminJwtDecoder")
    JwtDecoder adminJwtDecoder(
            @Value("${ticket-defender.security.admin.issuer:}") String issuer,
            @Value("${ticket-defender.security.admin.jwk-set-uri:}") String jwkSetUri,
            @Value("${ticket-defender.security.admin.audience:}") String audience) {
        return JwtDecoderFactory.create(issuer, jwkSetUri, audience, null);
    }

    @Bean("analysisJwtDecoder")
    JwtDecoder analysisJwtDecoder(
            @Value("${ticket-defender.security.analysis.issuer:}") String issuer,
            @Value("${ticket-defender.security.analysis.jwk-set-uri:}") String jwkSetUri,
            @Value("${ticket-defender.security.analysis.audience:}") String audience,
            @Value("${ticket-defender.security.analysis.client-id:}") String clientId) {
        if ((issuer != null && !issuer.isBlank()) && (clientId == null || clientId.isBlank())) {
            throw new IllegalStateException("Analysis JWT client ID must be configured");
        }
        return JwtDecoderFactory.create(issuer, jwkSetUri, audience, clientId);
    }

    @Bean
    @Order(1)
    SecurityFilterChain analysisSecurity(HttpSecurity http,
            @Qualifier("analysisJwtDecoder") JwtDecoder decoder) throws Exception {
        return common(http)
                .securityMatcher("/api/v1/audits/analyze")
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                .oauth2ResourceServer(resource -> resource.jwt(jwt -> jwt.decoder(decoder)))
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain publicFanReportSecurity(HttpSecurity http,
            @Value("${ticket-defender.fan-report.enabled:false}") boolean enabled) throws Exception {
        return common(http)
                .securityMatcher("/api/v1/fan-reports", "/api/v1/fan-reports/lookup")
                .authorizeHttpRequests(requests -> {
                    if (enabled) {
                        requests.requestMatchers(HttpMethod.POST, "/api/v1/fan-reports",
                                "/api/v1/fan-reports/lookup").permitAll();
                    }
                    requests.anyRequest().denyAll();
                })
                .build();
    }

    @Bean
    @Order(3)
    SecurityFilterChain adminSecurity(HttpSecurity http,
            @Qualifier("adminJwtDecoder") JwtDecoder decoder) throws Exception {
        return common(http)
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/audits/*/report").authenticated()
                        // PR 7 조사 대상 경로입니다. 역할, 공연 멤버십, 사유, 감사 기록은 InvestigationTargetService가 확인합니다.
                        .requestMatchers(HttpMethod.GET,
                                "/api/v1/admin/events/*/multi-event/*/candidates/*/targets",
                                "/api/v1/admin/events/*/ledger-track1/performances/*/bulk-analysis-jobs/*/clusters/*/targets",
                                "/api/v1/admin/events/*/investigation-reference-audits").authenticated()
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/admin/events/*/multi-event/*/candidates/*/targets/reveal",
                                "/api/v1/admin/events/*/multi-event/*/candidates/*/targets/export",
                                "/api/v1/admin/events/*/ledger-track1/performances/*/bulk-analysis-jobs/*/clusters/*/targets/reveal",
                                "/api/v1/admin/events/*/ledger-track1/performances/*/bulk-analysis-jobs/*/clusters/*/targets/export").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/admin/track1/clusters",
                                "/api/v1/admin/track1/clusters/detail", "/api/v1/admin/events/*/ledger-track1/performances/*/analysis-runs",
                                "/api/v1/admin/events/*/ledger-track1/performances/*/analysis-runs/*").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/admin/analysis-runs",
                                "/api/v1/admin/operations/settings").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/admin/events").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/admin/fan-reports",
                                "/api/v1/admin/fan-reports/*").authenticated()
                        .requestMatchers("/api/v1/admin/ledger-imports", "/api/v1/admin/ledger-imports/**").authenticated()
                        .requestMatchers("/api/v1/admin/multi-event-investigations",
                                "/api/v1/admin/multi-event-investigations/**").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/v1/cases",
                                "/api/v1/cases/*/transitions",
                                "/api/v1/cases/*/evidence-snapshots",
                                "/api/v1/cases/*/report-versions",
                                "/api/v1/cases/*/evidence-verifications",
                                "/api/v1/cases/*/approval-requests",
                                "/api/v1/approval-requests/*/review-package",
                                "/api/v1/approval-requests/*/decision",
                                "/api/v1/approval-requests/*/withdraw",
                                 "/api/v1/admin/fan-reports/*/evidence/*/listing-analyses",
                                 "/api/v1/admin/fan-reports/*/evidence/*/listing-analyses/*/candidate-matches",
                                 "/api/v1/admin/fan-reports/*/performance-link/withdrawals",
                                 "/api/v1/admin/events/*/verified-performances",
                                 "/api/v1/admin/events/*/verified-performances/*/withdrawals",
                                 "/api/v1/admin/events/*/exp3-resource-retention-policies",
                                 "/api/v1/admin/events/*/purchase-limit-policies",
                                 "/api/v1/admin/events/*/purchase-limit-policies/*/withdrawals",
                                 "/api/v1/admin/events/*/reservation-imports",
                                 "/api/v1/admin/events/*/track1-quantity/ledger-imports",
                                 "/api/v1/admin/events/*/track1-quantity/analysis-runs",
                                 "/api/v1/admin/events/*/ledger-track1/versions/*/signals").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/cases",
                                "/api/v1/cases/*", "/api/v1/cases/*/sources",
                                "/api/v1/cases/*/track1-candidate-links",
                                "/api/v1/cases/*/activities",
                                "/api/v1/cases/*/workflow",
                                "/api/v1/cases/*/approval-audit-events",
                                "/api/v1/cases/*/evidence-snapshots",
                                "/api/v1/cases/*/evidence-snapshots/*",
                                "/api/v1/cases/*/report-versions",
                                "/api/v1/cases/*/evidence-verifications",
                                "/api/v1/cases/*/integrity-evaluation",
                                "/api/v1/report-versions/*",
                                "/api/v1/approval-requests/*",
                                "/api/v1/approval-requests/*/review-package",
                                "/api/v1/admin/fan-reports/*/evidence/*/listing-analyses",
                                "/api/v1/admin/fan-reports/*/evidence/*/listing-analyses/*/candidate-matches",
                                "/api/v1/admin/fan-reports/*/performance-link",
                                "/api/v1/admin/events/*/verified-performances", "/api/v1/admin/events/*/purchase-limit-policies",
                                "/api/v1/admin/events/*/exp3-resource-retention-policies",
                                "/api/v1/admin/events/*/track1-quantity/ledger-imports",
                                "/api/v1/admin/events/*/track1-quantity/analysis-runs",
                                "/api/v1/admin/events/*/track1-quantity/analysis-runs/*",
                                "/api/v1/admin/me", "/api/v1/admin/events/*/approval-requests",
                                "/api/v1/admin/events/*/approval-audit-events", "/api/v1/admin/events/*/workflow-summary",
                                "/api/v1/admin/events/*/reservation-imports",
                                "/api/v1/admin/fan-reports/*/evidence/*/content").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/v1/approval-decisions/*/official-pdf-issuances",
                                "/api/v1/official-pdf-issuances/*/retry").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/approval-decisions/*/official-pdf-eligibility",
                                "/api/v1/official-pdf-issuances/*", "/api/v1/official-pdf-issuances/*/download",
                                "/api/v1/report-versions/*/official-pdf-issuances").authenticated()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/cases/*/assignee").authenticated()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/admin/fan-reports/*/performance-link").authenticated()
                        .requestMatchers(HttpMethod.PATCH, "/api/v1/admin/events/*/verified-performances/*",
                                "/api/v1/admin/events/*/purchase-limit-policies/*").authenticated()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(resource -> resource.jwt(jwt -> jwt.decoder(decoder)))
                .build();
    }

    private HttpSecurity common(HttpSecurity http) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(new BearerTokenAuthenticationEntryPoint())
                        .accessDeniedHandler((request, response, exception) -> response.sendError(403)));
    }
}
