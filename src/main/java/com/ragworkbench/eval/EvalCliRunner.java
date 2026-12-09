package com.ragworkbench.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ragworkbench.api.EvaluationService.Options;
import com.ragworkbench.contract.EvalGroupMetrics;
import com.ragworkbench.contract.EvalQuestionDiff;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.IntStream;

@Component
@ConditionalOnProperty(name = "rag.eval.run-on-startup", havingValue = "true")
final class EvalCliRunner implements ApplicationRunner {
    private final EvaluationRunnerService evaluation;
    private final ObjectMapper json;

    EvalCliRunner(EvaluationRunnerService evaluation, ObjectMapper json) {
        this.evaluation = evaluation;
        this.json = json;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        var completed = evaluation.runWithQuestions(new Options(null, null, null), null);
        System.out.println(json.writeValueAsString(summary(completed)));
    }

    ObjectNode summary(EvaluationRunnerService.Completed completed) {
        var report = completed.report();
        var questions = completed.questions();
        var unanswerable = IntStream.range(0, questions.size())
                .filter(index -> Boolean.FALSE.equals(questions.get(index).answerable())).boxed().toList();
        var answerable = IntStream.range(0, questions.size())
                .filter(index -> !Boolean.FALSE.equals(questions.get(index).answerable())).boxed().toList();
        var summary = json.createObjectNode().put("id", report.id()).put("datasetId", report.datasetId())
                .put("path", completed.path().toString()).put("questionCount", questions.size())
                .put("answerableCount", answerable.size()).put("unanswerableCount", unanswerable.size());
        summary.set("groups", json.valueToTree(report.groups()));
        if (Boolean.TRUE.equals(report.partial())) {
            summary.put("partial", true).put("abortCode", report.abortCode())
                    .put("abortedGroup", report.abortedGroup().value()).put("abortedQuestionId", report.abortedQuestionId());
        }
        var metrics = summary.putArray("metrics");
        for (int index = 0; index < report.metrics().size(); index++) {
            EvalGroupMetrics group = report.metrics().get(index);
            int start = index * questions.size();
            List<EvalQuestionDiff> groupDiffs = report.questions().subList(start, start + questions.size());
            long trueRefusals = countRefusals(groupDiffs, unanswerable);
            long falseRefusals = countRefusals(groupDiffs, answerable);
            ObjectNode row = metrics.addObject().put("group", group.group().value()).put("recallAt10", group.recallAt10())
                    .put("deltaRecallAt10VsB0", group.deltaRecallAt10VsB0()).put("p50LatencyMs", group.p50LatencyMs())
                    .put("trueRefusalCount", trueRefusals).put("falseRefusalCount", falseRefusals);
            putRate(row, "trueRefusalRate", trueRefusals, unanswerable.size());
            putRate(row, "falseRefusalRate", falseRefusals, answerable.size());
        }
        return summary;
    }

    private static long countRefusals(List<EvalQuestionDiff> diffs, List<Integer> questionIndices) {
        return questionIndices.stream().filter(index -> Boolean.TRUE.equals(diffs.get(index).refused())).count();
    }

    private static void putRate(ObjectNode row, String name, long count, int total) {
        if (total == 0) row.putNull(name);
        else row.put(name, (double) count / total);
    }
}
