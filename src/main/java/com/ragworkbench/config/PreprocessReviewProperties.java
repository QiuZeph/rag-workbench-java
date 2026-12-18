package com.ragworkbench.config;

import com.ragworkbench.contract.ReviewMode;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.util.List;

@ConfigurationProperties("rag.review")
@Validated
public record PreprocessReviewProperties(
        @NotNull ReviewMode defaultMode,
        List<String> forcedManualDepartments,
        List<String> forcedManualKeywords,
        @DecimalMin("0.01") @DecimalMax("1.0") double garbledErrorRatio,
        @DecimalMin("0.005") @DecimalMax("1.0") double garbledReviewRatio,
        @Min(1) int replacementCharReviewCount,
        @DecimalMin("0.001") @DecimalMax("1.0") double zeroWidthWarningRatio,
        @DecimalMin("0.01") @DecimalMax("1.0") double zeroWidthReviewRatio,
        @DecimalMin("0.05") @DecimalMax("1.0") double duplicateChunkWarningRatio,
        @DecimalMin("0.1") @DecimalMax("1.0") double duplicateChunkReviewRatio,
        @DecimalMin("0.0") @DecimalMax("1.0") double ocrMinConfidence,
        @DecimalMin("0.05") @DecimalMax("1.0") double missingPageCoverageRatio,
        @Min(1) int shortChunkChars,
        @Min(100) int oversizedChunkUnitsWarning,
        @Min(200) int oversizedChunkUnitsReview,
        @DecimalMin("0.0") double bboxTolerancePt,
        @Min(2) int tableMaxRowsPerChunk
) {
    @ConstructorBinding
    public PreprocessReviewProperties(
            @DefaultValue("on_risk") String defaultMode,
            @DefaultValue({"finance", "legal"}) List<String> forcedManualDepartments,
            @DefaultValue({"合同", "财务制度", "审批规范"}) List<String> forcedManualKeywords,
            @DefaultValue("0.30") double garbledErrorRatio,
            @DefaultValue("0.08") double garbledReviewRatio,
            @DefaultValue("1") int replacementCharReviewCount,
            @DefaultValue("0.02") double zeroWidthWarningRatio,
            @DefaultValue("0.10") double zeroWidthReviewRatio,
            @DefaultValue("0.25") double duplicateChunkWarningRatio,
            @DefaultValue("0.40") double duplicateChunkReviewRatio,
            @DefaultValue("0.75") double ocrMinConfidence,
            @DefaultValue("0.25") double missingPageCoverageRatio,
            @DefaultValue("8") int shortChunkChars,
            @DefaultValue("1800") int oversizedChunkUnitsWarning,
            @DefaultValue("3500") int oversizedChunkUnitsReview,
            @DefaultValue("5.0") double bboxTolerancePt,
            @DefaultValue("20") int tableMaxRowsPerChunk) {
        this(ReviewMode.fromValue(defaultMode == null || defaultMode.isBlank() ? "on_risk" : defaultMode.strip()),
                forcedManualDepartments == null ? List.of() : List.copyOf(forcedManualDepartments),
                forcedManualKeywords == null ? List.of() : List.copyOf(forcedManualKeywords),
                garbledErrorRatio, garbledReviewRatio, replacementCharReviewCount,
                zeroWidthWarningRatio, zeroWidthReviewRatio, duplicateChunkWarningRatio,
                duplicateChunkReviewRatio, ocrMinConfidence, missingPageCoverageRatio,
                shortChunkChars, oversizedChunkUnitsWarning, oversizedChunkUnitsReview,
                bboxTolerancePt, tableMaxRowsPerChunk);
    }

    public static PreprocessReviewProperties defaults() {
        return new PreprocessReviewProperties("on_risk", List.of("finance", "legal"),
                List.of("合同", "财务制度", "审批规范"),
                0.30, 0.08, 1, 0.02, 0.10, 0.25, 0.40, 0.75, 0.25, 8, 1800, 3500, 5.0, 20);
    }

    public boolean requiresForcedManual(String docName, String department) {
        if (department != null && !department.isBlank()) {
            String normDept = department.strip().toLowerCase(java.util.Locale.ROOT);
            for (String forced : forcedManualDepartments) {
                if (forced != null && normDept.equals(forced.strip().toLowerCase(java.util.Locale.ROOT))) {
                    return true;
                }
            }
        }
        if (docName != null && !docName.isBlank()) {
            String lower = docName.toLowerCase(java.util.Locale.ROOT);
            for (String kw : forcedManualKeywords) {
                if (kw != null && !kw.isBlank() && lower.contains(kw.toLowerCase(java.util.Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    public ReviewMode effectiveMode(ReviewMode requested, String docName, String department) {
        if (requiresForcedManual(docName, department)) {
            return ReviewMode.MANUAL;
        }
        return requested != null ? requested : defaultMode;
    }
}
