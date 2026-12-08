package com.ragworkbench.eval;

import com.ragworkbench.contract.EvalGroup;
import org.springframework.boot.context.properties.ConfigurationProperties;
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
        Path outputPath
) {
    public EvalProperties {
        if (datasetPath != null && datasetPath.toString().isBlank()) datasetPath = null;
        if (outputPath != null && outputPath.toString().isBlank()) outputPath = null;
        if (datasetId != null && datasetId.isBlank()) datasetId = null;
    }
}
