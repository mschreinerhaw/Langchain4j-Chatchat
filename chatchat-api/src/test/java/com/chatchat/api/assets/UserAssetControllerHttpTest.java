package com.chatchat.api.assets;

import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.api.enterprise.controller.ReportExportController;
import org.springframework.test.util.ReflectionTestUtils;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real HTTP argument binding + SQL owner policy. The fixture supplies authenticated principal attributes. */
class UserAssetControllerHttpTest {
    final ReportExportController exports = mock(ReportExportController.class);
    MockMvc mvc;UserAssetService assets;
    final String route="/api/v1/data-science/user-assets";
    @BeforeEach void setup(){
        var db=new DriverManagerDataSource("jdbc:h2:mem:asset-http-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("assets/schema.sql")).execute(db);
        var config=new AssetStorageProperties();assets=new UserAssetService(new JdbcTemplate(db),new DataSourceTransactionManager(db),new UserAssetServiceTest.MemoryBlobs(),config);
        var access=mock(ObjectAccessService.class);
        when(access.tenant(any())).thenReturn("tenant");
        when(access.user(any())).thenAnswer(call->((HttpServletRequest)call.getArgument(0)).getHeader("X-Test-Principal"));
        var controller = new UserAssetController(assets,access,config);
        ReflectionTestUtils.setField(controller, "reportExports", exports);
        mvc=MockMvcBuilders.standaloneSetup(controller).build();
    }
    @Test void uploadListFilterInfoDownloadDeleteBindRealHttpParameters()throws Exception{
        byte[] data="a,b\n1,2".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        mvc.perform(multipart(route).file(new MockMultipartFile("file","input.csv","text/csv",data)).accept("application/json").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("AVAILABLE"));
        var file=assets.list(new UserAssetService.Owner("tenant","alice"),null,null,10).get(0);
        mvc.perform(get(route).param("kind","DOCUMENT").param("limit","10").accept("application/json").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").value(file.id()));
        mvc.perform(get(route+"/"+file.id()).header("X-Test-Principal","alice")).andExpect(status().isOk());
        mvc.perform(get(route+"/"+file.id()+"/content").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(content().bytes(data)).andExpect(header().string("Cache-Control","no-store"));
        mvc.perform(delete(route+"/"+file.id()).header("X-Test-Principal","alice")).andExpect(status().isOk());
        mvc.perform(get(route+"/"+file.id()+"/content").header("X-Test-Principal","alice")).andExpect(status().isNotFound());
    }
    @Test void forgedUserQueryCannotOverrideAuthenticatedOwner()throws Exception{
        var file=assets.upload(new UserAssetService.Owner("tenant","alice"),"input.csv",new byte[]{65});
        mvc.perform(get(route+"/"+file.id()+"/content").param("userId","alice").header("X-Test-Principal","bob")).andExpect(status().isNotFound());
        mvc.perform(get(route+"/"+file.id()+"/content")).andExpect(status().isUnauthorized());
    }
    @Test void chatAliasUsesTheSameOwnerBoundary()throws Exception{
        var file=assets.upload(new UserAssetService.Owner("tenant","alice"),"input.md",new byte[]{65});
        mvc.perform(get("/api/v1/interactions/user-assets/"+file.id()+"/content").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(content().bytes(new byte[]{65}));
        mvc.perform(get("/api/v1/interactions/user-assets/"+file.id()+"/content").header("X-Test-Principal","bob"))
            .andExpect(status().isNotFound());
    }
    @Test void paginationStaysWithinTheAuthenticatedOwner()throws Exception{
        var alice=new UserAssetService.Owner("tenant","alice");
        var first=assets.upload(alice,"first.md",new byte[]{65});var second=assets.upload(alice,"second.md",new byte[]{66});
        assets.upload(new UserAssetService.Owner("tenant","bob"),"private.md",new byte[]{67});
        var ordered=assets.list(alice,null,null,10);
        mvc.perform(get(route).param("limit","1").param("offset","1").accept("application/json").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].id").value(ordered.get(1).id()));
    }
    @Test void defaultCatalogHidesRuntimeEvidenceWithoutDeletingOrBreakingExplicitTaskReads()throws Exception{
        var alice=new UserAssetService.Owner("tenant","alice");var upload=assets.upload(alice,"user.md",new byte[]{65});
        var runtime=assets.store(alice,UserAssetService.Kind.DOCUMENT,"task","run","snapshot","input.md","text/plain",new byte[]{66});
        mvc.perform(get(route).accept("application/json").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].id").value(upload.id()));
        mvc.perform(get(route).param("personalOnly","false").param("taskId","task").accept("application/json").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").value(runtime.id()));
        assertThat(assets.read(alice,runtime.id())).isEqualTo(new byte[]{66});
    }
    @Test void htmlBundleUsesOnlyOwnedSameTaskRunDeliveryResources()throws Exception{
        var alice=new UserAssetService.Owner("tenant","alice");
        var entry=assets.store(alice,UserAssetService.Kind.ARTIFACT,"task","run","coding-node:v1:output/site/report.html","report.html","text/html","<h1>Report</h1>".getBytes());
        var alternate=assets.store(alice,UserAssetService.Kind.ARTIFACT,"task","run",
            "coding-node:v1:output/site/extra.html","extra.html","text/html","<h1>Extra</h1>".getBytes());
        mvc.perform(get(route+"/"+alternate.id()+"/content").header("X-Test-Principal","alice")).andExpect(status().isOk());
        assets.store(alice,UserAssetService.Kind.CODE,"task","run","coding-node:v1:output/site/app.js","app.js","text/javascript",new byte[]{65});
        assets.store(alice,UserAssetService.Kind.ARTIFACT,"task","foreign-run","coding-node:v1:output/secret.json","secret.json","application/json",new byte[]{66});
        assets.store(new UserAssetService.Owner("tenant","bob"),UserAssetService.Kind.ARTIFACT,"task","run","coding-node:v1:output/private.json","private.json","application/json",new byte[]{67});
        mvc.perform(get(route+"/"+entry.id()+"/report-bundle").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.report.taskId").value("task")).andExpect(jsonPath("$.data.files.length()").value(2));
        mvc.perform(get(route+"/"+entry.id()+"/report-bundle").header("X-Test-Principal","bob")).andExpect(status().isNotFound());
        mvc.perform(get(route+"/"+entry.id()+"/content").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(content().bytes("<h1>Report</h1>".getBytes()))
            .andExpect(content().contentType("application/octet-stream"))
            .andExpect(header().string("X-Content-Type-Options","nosniff"));
        mvc.perform(get(route+"/"+entry.id()+"/content").header("X-Test-Principal","bob")).andExpect(status().isNotFound());
        mvc.perform(get(route+"/"+entry.id()+"/report-bundle")).andExpect(status().isUnauthorized());
        verify(exports, times(1)).requireFileDownload(any(),eq(entry.id()));
        doThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN))
            .when(exports).requireFileDownload(any(),eq(entry.id()));
        mvc.perform(get(route+"/"+entry.id()+"/content").header("X-Test-Principal","alice"))
            .andExpect(status().isForbidden());
        var stopped=assets.store(alice,UserAssetService.Kind.ARTIFACT,"task","run",
            "coding-node-partial:s0:output/report/original.html","original.html","application/octet-stream","<h1>Recovered</h1>".getBytes());
        mvc.perform(get(route+"/"+stopped.id()+"/content").header("X-Test-Principal","alice"))
            .andExpect(status().isOk()).andExpect(content().contentType("application/octet-stream"))
            .andExpect(header().string("X-Content-Type-Options","nosniff"));
        mvc.perform(get(route+"/"+stopped.id()+"/content").header("X-Test-Principal","bob"))
            .andExpect(status().isNotFound());
        var uploaded=assets.store(alice,UserAssetService.Kind.DOCUMENT,"","","upload","unregistered.html","text/html","<h1>Not a delivery</h1>".getBytes());
        mvc.perform(get(route+"/"+uploaded.id()+"/report-bundle").header("X-Test-Principal","alice")).andExpect(status().isForbidden());
        mvc.perform(get(route+"/"+uploaded.id()+"/content").header("X-Test-Principal","alice")).andExpect(status().isForbidden());
    }

    @Test void executionLogBytesCannotBypassTheRedactedMonitor()throws Exception{
        var owner=new UserAssetService.Owner("tenant","alice");
        for(String name:java.util.List.of("command-record-stdout.txt","native-provider-events.json")){
            var asset=assets.store(owner,UserAssetService.Kind.LOG,"task","run",name,name,"text/plain",new byte[]{65});
            mvc.perform(get(route+"/"+asset.id()+"/content").header("X-Test-Principal","alice")).andExpect(status().isForbidden());
            mvc.perform(get(route+"/"+asset.id()+"/rows").header("X-Test-Principal","alice")).andExpect(status().isForbidden());
        }
    }
}
