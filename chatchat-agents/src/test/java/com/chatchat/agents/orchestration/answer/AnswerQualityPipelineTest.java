package com.chatchat.agents.orchestration.answer;


import com.chatchat.agents.orchestration.AgentOrchestrator;

import com.chatchat.agents.orchestration.answer.AgentAnswerFinalizer;
import com.chatchat.agents.protocol.AnswerContract;
import com.chatchat.agents.orchestration.answer.AnswerContractCompiler;
import com.chatchat.agents.orchestration.evidence.EvidenceSufficiencyGate;


import com.chatchat.common.interaction.InteractionToolTrace;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class AnswerQualityPipelineTest {

    @Test
    void compilesTheSameContractShapeAcrossUnrelatedBusinessScenarios() {
        AnswerContractCompiler compiler = new AnswerContractCompiler();
        List<String> requests = List.of(
            "比较两组经营指标；说明差异与风险",
            "总结所附制度文件；列出关键依据",
            "分析服务异常；给出排查步骤"
        );

        List<AnswerContract> contracts = requests.stream()
            .map(request -> compiler.compile(request, "结论优先", Map.of()))
            .toList();

        assertThat(contracts).allSatisfy(contract -> {
            assertThat(contract.contractVersion()).isEqualTo(AnswerContract.VERSION);
            assertThat(contract.outputFormat()).isEqualTo("MARKDOWN");
            assertThat(contract.evidencePolicy()).isEqualTo(AnswerContract.EVIDENCE_OPTIONAL);
            assertThat(contract.constraints()).containsExactly("结论优先");
            assertThat(contract.deliverables()).hasSize(2);
        });
        assertThat(contracts).extracting(AnswerContract::goal).containsExactlyElementsOf(requests);
    }

    @Test
    void explicitRuntimeMetadataOverridesDefaultsWithoutDomainBranches() {
        AnswerContract contract = new AnswerContractCompiler().compile(
            "生成交付结果",
            null,
            Map.of(
                "requiredDeliverables", List.of("结论", "依据", "限制"),
                "answerOutputFormat", "json",
                "responseLanguage", "zh-CN",
                "evidenceRequired", true,
                "responseSchema", "result.v2"
            )
        );

        assertThat(contract.deliverables()).containsExactly("结论", "依据", "限制");
        assertThat(contract.outputFormat()).isEqualTo("JSON");
        assertThat(contract.language()).isEqualTo("ZH-CN");
        assertThat(contract.evidencePolicy()).isEqualTo(AnswerContract.EVIDENCE_REQUIRED);
        assertThat(contract.constraints()).contains("responseSchema=result.v2");
    }

    @Test
    void evidenceGateBlocksStrongClaimsWhenRequiredEvidenceIsUnavailable() {
        AnswerContract required = new AnswerContractCompiler().compile(
            "回答问题", null, Map.of("evidenceRequired", true));
        EvidenceSufficiencyGate gate = new EvidenceSufficiencyGate();

        EvidenceSufficiencyGate.Decision missing = gate.evaluate(required, List.of());
        EvidenceSufficiencyGate.Decision partial = gate.evaluate(required, List.of(
            "evidence_v1 EvidenceChunk ref=doc://a#chunk=1",
            "tool observation reports failure"
        ));

        assertThat(missing.status()).isEqualTo(EvidenceSufficiencyGate.INSUFFICIENT);
        assertThat(missing.strongClaimsAllowed()).isFalse();
        assertThat(missing.retrieveMoreRecommended()).isTrue();
        assertThat(partial.status()).isEqualTo(EvidenceSufficiencyGate.PARTIAL);
        assertThat(partial.strongClaimsAllowed()).isTrue();
    }

    @Test
    void nonEmptyRuntimeEvidenceCannotPublishAWholeReportDataRefusal() {
        AgentAnswerFinalizer finalizer = new AgentAnswerFinalizer();
        String refusal = "## Result\n\nThere is not enough data and this cannot be analyzed.";
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("analysisReportContract", Map.of(
            "schemaVersion", "analysis_report_contract.v1",
            "reportType", "MODEL_REPORT",
            "sourceStage", "DRIVER",
            "renderedText", refusal
        ));
        InteractionToolTrace trace = InteractionToolTrace.builder()
            .toolName("data_query")
            .success(true)
            .output("{\"data\":{\"records\":[{\"value\":42}]}}")
            .build();

        AgentOrchestrator.AgentExecutionResult result = finalizer.finishExecution(
            refusal, List.of(trace), metadata, List.of("result.records[0].value=42"));

        assertThat(result.answer())
            .contains("数据分析暂时不可用")
            .doesNotContain("Runtime 已确认本次执行返回了", "cannot be analyzed");
        assertThat(result.metadata())
            .containsEntry("availableDataRefusalRejected", true)
            .containsEntry("modelAuthoredReportRequired", true)
            .containsEntry("finalPayloadFallbackReason", "MODEL_AUTHORED_REPORT_REFUSED_AVAILABLE_DATA")
            .doesNotContainKey("availableDataAnalysisFallbackApplied");
    }

    @Test
    void compilerAndGateRemainStatelessUnderParallelScenarioPressure() {
        AnswerContractCompiler compiler = new AnswerContractCompiler();
        EvidenceSufficiencyGate gate = new EvidenceSufficiencyGate();
        Map<Integer, String> results = new ConcurrentHashMap<>();

        IntStream.range(0, 1_000).parallel().forEach(index -> {
            String request = "场景-" + index + "；输出项-" + index;
            AnswerContract contract = compiler.compile(request, null,
                Map.of("evidenceRequired", index % 2 == 0));
            List<String> observations = index % 3 == 0
                ? List.of("evidence_v1 EvidenceChunk ref=doc://" + index + "#chunk=1")
                : new ArrayList<>();
            EvidenceSufficiencyGate.Decision decision = gate.evaluate(contract, observations);
            results.put(index, contract.goal() + "|" + decision.status());
        });

        assertThat(results).hasSize(1_000);
        IntStream.range(0, 1_000).forEach(index ->
            assertThat(results.get(index)).startsWith("场景-" + index + "；输出项-" + index + "|"));
    }
}
