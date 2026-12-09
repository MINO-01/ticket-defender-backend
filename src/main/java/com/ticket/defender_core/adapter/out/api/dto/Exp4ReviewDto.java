package com.ticket.defender_core.adapter.out.api.dto;

import java.util.List;
import java.util.UUID;

/** Additive exp4 read contract. Internal HMAC records never become browser records. */
public final class Exp4ReviewDto {
    private Exp4ReviewDto() { }
    public static final String SCORE_VERSION = "exp4-v2-verified-excess-rank";
    public static final String GROUPING_VERSION = "exp4-minimal-review-v1";
    public static final String BAND_MEANING = "INHERITED_V1_SOURCE_BAND_NOT_V2_BAND";
    public static final String SCORE_MEANING = "RESEARCH_RANK_MEAN_V1_MAX_SCORE_AND_VERIFIED_EXCESS_ACCOUNT_FRACTION";
    public record Binding(UUID tenantId, String supplierNamespace, String ledgerVersionSetDigest, String hmacKeyVersion) { }
    public record SourceScore(String candidateId, Double score) { }
    public record Breakdown(Double sourceScore, Double verifiedExcessAccountFraction, Integer memberCount,
            Integer accountsWithVerifiedQuantity, Integer accountsWithVerifiedExcess,
            Integer accountsWithRepeatedVerifiedExcess, Integer verifiedActiveAccountScopePairs,
            Integer verifiedExcessAccountScopePairs, Integer sourceScopeCount, Integer verifiedScopeCount,
            String quantityEvidenceStatus) { }
    public record ReviewUnit(Integer rank, String candidateId, Double score, Double v1Score, String priorityBand,
            String representativeCandidateId, List<String> sourceCandidateIds, List<SourceScore> sourceScores,
            String kind, String scoreMeaning, String scoreVersion, String priorityBandMeaning,
            Breakdown scoreBreakdownV2) { }
    public record ReviewPage(UUID jobId, String ledgerVersionSetDigest, String scoreVersion, String groupingVersion,
            String cursor, String nextCursor, Integer totalCount, List<ReviewUnit> records) { }
    /** Data-only DTO. Never return this record from a controller. */
    public record InternalMemberPage(UUID jobId, String ledgerVersionSetDigest, String scoreVersion, String groupingVersion,
            String cursor, String nextCursor, Integer totalCount, String candidateId, List<String> records) { }
    public record SourcePage(UUID jobId, String ledgerVersionSetDigest, String scoreVersion, String groupingVersion,
            String cursor, String nextCursor, Integer totalCount, String candidateId,
            List<MultiEventAnalysisDto.CandidateSummary> records) { }
    public record Member(String memberId) { }
    public record Page<T>(UUID runId, String ledgerVersionSetDigest, String scoreVersion, String groupingVersion,
            String cursor, String nextCursor, int totalCount, String candidateId, List<T> records) { }
}
