package com.chatchat.api.runtime.coding.analysis;

import com.chatchat.api.datascience.python.AnalysisProgramLibrary;
import com.chatchat.api.datascience.python.PythonCodeReuseService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.PythonCodeProject;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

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

    @Test void suppliesPublishedSourceWithoutAutomaticallySelectingItForExecution() {
        var library=mock(AnalysisProgramLibrary.class);
        var scope=new KernelDataScope("tenant","owner","request",null,"run",null,Map.of());
        var actor=new PythonCodeReuseService.Actor("tenant","owner","owner");
        var metadata=new AnalysisProgramLibrary.Metadata("profile","1.0.0",null,"Profile","observability",
            "Profile snapshot fields",List.of("profile"),List.of(new AnalysisProgramLibrary.Input("STATUS",List.of("name"))),
            List.of(),List.of(AnalysisProgramLibrary.NATIVE_OUTPUT),"1.0.0");
        var program=new AnalysisProgramLibrary.Program(metadata,AnalysisProgramLibrary.Status.PUBLISHED,
            "asset","a".repeat(64),"profile.py",List.of(),null);
        var project=new PythonCodeProject.Project("profile.py",List.of(new PythonCodeProject.File("profile.py","print('ready')")));
        when(library.search(eq(actor),any())).thenReturn(List.of(program));
        when(library.binding(actor,"agent","profile data")).thenReturn(Optional.empty());
        when(library.publishedProject(actor,program)).thenReturn(Optional.of(project));
        var input=new NativePublishedAnalysisPrograms.Source("STATUS","dataset",List.of("name"),true);
        var selected=NativePublishedAnalysisPrograms.discover(library,scope,"task","agent","profile data","1.0.0",List.of(input),true);
        assertThat(selected.execution()).isNull();
        assertThat(selected.reusable()).singleElement().satisfies(row->assertThat(row)
            .containsEntry("project",project).containsEntry("artifactSha256",program.sha256()));
        var incompatible=NativePublishedAnalysisPrograms.discover(library,scope,"task","agent","profile data","2.0.0",List.of(input),true);
        assertThat(incompatible.reusable()).isEmpty();
        verify(library,times(1)).publishedProject(actor,program);
    }
}
