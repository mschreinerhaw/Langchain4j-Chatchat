package com.chatchat.api.runtime.coding.analysis;

import com.chatchat.api.datascience.python.AnalysisProgramLibrary;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class NativePublishedAnalysisProgramsTest {
    @Test void matchesOnlyCompleteUnambiguousDeclaredInputs() {
        var required = List.of(new AnalysisProgramLibrary.Input("STATUS", List.of("variable_name")));
        var compatible = new NativePublishedAnalysisPrograms.Source("STATUS", "dataset-a", List.of("Variable_name"), true);
        assertThat(NativePublishedAnalysisPrograms.match(required, List.of(compatible)))
            .singleElement().satisfies(value -> assertThat(value).containsEntry("datasetReference", "dataset-a"));
        var missingField = new NativePublishedAnalysisPrograms.Source("STATUS", "dataset-b", List.of("other"), true);
        var incomplete = new NativePublishedAnalysisPrograms.Source("STATUS", "dataset-c", List.of("Variable_name"), false);
        assertThat(NativePublishedAnalysisPrograms.match(required, List.of(missingField))).isNull();
        assertThat(NativePublishedAnalysisPrograms.match(required, List.of(incomplete))).isNull();
        assertThat(NativePublishedAnalysisPrograms.match(required, List.of(compatible, compatible))).isNull();
    }
}
