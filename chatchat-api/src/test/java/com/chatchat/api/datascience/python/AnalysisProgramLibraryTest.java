package com.chatchat.api.datascience.python;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.runtime.coding.PythonCodeProject;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.HashMap;

import static com.chatchat.api.datascience.python.AnalysisProgramLibrary.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalysisProgramLibraryTest {
    @Test
    void scopesDiscoveryAndCodeAndPreservesVersionAcrossTransitions() {
        var db = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        try {
            new ResourceDatabasePopulator(new ClassPathResource("runtime-evidence-schema.sql")).execute(db);
            var json = new ObjectMapper();
            var checkpoints = new JdbcRuntimeEvidenceStore(new JdbcTemplate(db), json, new DataSourceTransactionManager(db));
            var assets = mock(UserAssetService.class);
            var owner = new PythonCodeReuseService.Actor("tenant-a", "owner", "owner");
            var other = new PythonCodeReuseService.Actor("tenant-a", "other", "other");
            var foreign = new PythonCodeReuseService.Actor("tenant-b", "owner", "owner");
            var library = new AnalysisProgramLibrary(assets, checkpoints, json);
            var input = new AnalysisProgramLibrary.Input("accounts", List.of("debt"));
            var metadata = new AnalysisProgramLibrary.Metadata("account-debt", "1.0.0", null,
                "Debt summary", "securities", "Sum debt by branch", List.of("debt"),
                List.of(input), List.of("period"), List.of("total_debt"), "0.1.0");
            var receipt = new AnalysisProgramLibrary.Receipt("request", "task", "execution", "hash", "PASSED");
            var project = new PythonCodeProject.Project("main.py", List.of(new PythonCodeProject.File("main.py", "print(1)")));
            var objects = new HashMap<String, byte[]>();
            when(assets.read(eq(owner.owner()), anyString())).thenAnswer(call -> objects.get(call.getArgument(1)));
            when(assets.store(eq(owner.owner()), eq(UserAssetService.Kind.CODE), anyString(), anyString(),
                anyString(), anyString(), eq("application/json"), any(byte[].class))).thenAnswer(call -> {
                    byte[] bytes = call.getArgument(7);
                    String digest = UserAssetService.hash(bytes);
                    objects.put(digest, bytes);
                    return new UserAssetService.File(digest, "CODE", "account-debt.json", "application/json",
                        digest, bytes.length, "AVAILABLE", "", "", "", 0);
                });

            String id = "account-debt@1.0.0";
            var candidate = library.save(owner, metadata, project, receipt);
            var filter = new AnalysisProgramLibrary.Filter("debt", "securities", "accounts", "debt",
                "period", "total_debt", "0.1.0", null);
            assertEquals(CANDIDATE, candidate.status());
            assertTrue(library.search(owner, filter).isEmpty());
            assertThrows(ResponseStatusException.class, () -> library.project(other, id));
            assertThrows(ResponseStatusException.class, () -> library.project(foreign, id));
            assertThrows(ResponseStatusException.class, () -> library.publishedSource(owner, id, "main.py"));
            assertEquals(PUBLISHED, library.transition(owner, id,
                new AnalysisProgramLibrary.Transition(CANDIDATE, PUBLISHED, candidate.sha256())).status());
            assertEquals(1, library.search(owner, filter).size());
            assertTrue(library.search(other, filter).isEmpty());
            assertTrue(library.search(foreign, filter).isEmpty());
            assertEquals("print(1)", library.publishedSource(owner, id, "main.py"));
            var replacement = new PythonCodeProject.Project("main.py", List.of(new PythonCodeProject.File("main.py", "print(2)")));
            assertThrows(ResponseStatusException.class, () -> library.save(owner, metadata, replacement, receipt));
            var nextMetadata = new AnalysisProgramLibrary.Metadata("account-debt", "1.1.0", "1.0.0",
                metadata.name(), metadata.domain(), metadata.description(), metadata.keywords(), metadata.inputs(),
                metadata.parameters(), metadata.outputs(), metadata.sdkVersion());
            var next = library.save(owner, nextMetadata, replacement, receipt);
            String nextId = "account-debt@1.1.0";
            library.transition(owner, nextId, new AnalysisProgramLibrary.Transition(CANDIDATE, PUBLISHED, next.sha256()));
            assertEquals("print(2)", library.publishedSource(owner, nextId, "main.py"));
            library.transition(owner, nextId, new AnalysisProgramLibrary.Transition(PUBLISHED, DISABLED, next.sha256()));
            assertEquals("print(1)", library.publishedSource(owner, id, "main.py"));
            library.transition(owner, id, new AnalysisProgramLibrary.Transition(PUBLISHED, DISABLED, candidate.sha256()));
            assertTrue(library.search(owner, filter).isEmpty());
            assertThrows(ResponseStatusException.class, () -> library.publishedSource(owner, id, "main.py"));
            library.transition(owner, id, new AnalysisProgramLibrary.Transition(DISABLED, PUBLISHED, candidate.sha256()));
            assertEquals("print(1)", library.publishedSource(owner, id, "main.py"));
            verify(assets, times(2)).store(any(), any(), anyString(), anyString(), anyString(),
                anyString(), anyString(), any(byte[].class));
        } finally {
            db.shutdown();
        }
    }
}
