package com.ragworkbench.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.ragworkbench.contract.EvalGroup;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.EvalReportSummary;
import com.ragworkbench.error.RagException;
import com.ragworkbench.storage.repo.Repository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/eval")
public class EvaluationController {
    private final Repository repository;
    private final EvaluationService evaluation;

    public EvaluationController(Repository repository, EvaluationService evaluation) {
        this.repository = repository;
        this.evaluation = evaluation;
    }

    @GetMapping("/reports")
    Map<String, List<EvalReportSummary>> reports() {
        return Map.of("reports", repository.reports().stream().sorted(Comparator.comparingLong(EvalReportDetail::createdAt).reversed())
                .map(report -> new EvalReportSummary(report.id(), report.datasetId(), report.createdAt(),
                        report.corpusVersion(), report.gitSha(), report.groups())).toList());
    }

    @GetMapping("/reports/{id}")
    EvalReportDetail report(@PathVariable String id) {
        return repository.report(id).orElseThrow(() -> RagException.notFound("评测报告"));
    }

    @PostMapping("/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    EvaluationService.Started run(@RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        var groups = input.list("groups", 1, 6, node -> ApiInput.enumValue(ApiInput.text(node, 2, false), EvalGroup::fromValue));
        return evaluation.start(new EvaluationService.Options(input.id("datasetId"), groups, input.bool("enableJudgeSample")));
    }
}

@Configuration(proxyBeanMethods = false)
class EvaluationConfiguration {
    @Bean
    @ConditionalOnMissingBean(EvaluationService.class)
    EvaluationService phaseThreeEvaluation() {
        return options -> new EvaluationService.Started(UUID.randomUUID().toString());
    }
}
