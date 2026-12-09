package com.ragworkbench.eval;

import com.ragworkbench.contract.EvalGroup;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.file.Path;
import java.util.List;

@ConfigurationProperties("rag.eval")
public record EvalProperties(
        @DefaultValue("eval") Path datasetDir,
        Path datasetPath,
        @DefaultValue("eval") Path reportDir,
        boolean runOnStartup,
        String datasetId,
        List<EvalGroup> groups,
        boolean enableJudgeSample,
        Path outputPath,
        @DefaultValue("10485760") long maxFileBytes,
        @DefaultValue("65536") int maxLineChars,
        @DefaultValue("10000") int maxQuestions
) {
    @ConstructorBinding
    public EvalProperties {
        if (datasetPath != null && datasetPath.toString().isBlank()) datasetPath = null;
        if (outputPath != null && outputPath.toString().isBlank()) outputPath = null;
        if (datasetId != null && datasetId.isBlank()) datasetId = null;
        if (maxFileBytes < 1 || maxLineChars < 1 || maxQuestions < 1) {
            throw new IllegalArgumentException("Evaluation dataset limits must be positive");
        }
    }

    public EvalProperties(Path datasetDir, Path datasetPath, Path reportDir, boolean runOnStartup, String datasetId,
                          List<EvalGroup> groups, boolean enableJudgeSample, Path outputPath) {
        this(datasetDir, datasetPath, reportDir, runOnStartup, datasetId, groups, enableJudgeSample, outputPath,
                10 * 1024 * 1024, 65_536, 10_000);
    }
}
