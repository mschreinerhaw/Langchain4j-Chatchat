package com.chatchat.api.assets;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.assertj.core.api.Assertions.*;

class SharedSpaceServiceTest {
    private final String tenant = "company-a";
    private final byte[] data = {1,2,3,4,5,6,7,8};
    private final UserAssetServiceTest.MemoryBlobs storage = new UserAssetServiceTest.MemoryBlobs();
    private SharedSpaceService spaces;
    private String id;

    @BeforeEach
    void setUp() {
        var datasource = new DriverManagerDataSource("jdbc:h2:mem:spaces-"+UUID.randomUUID()
            +";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("assets/schema.sql")).execute(datasource);
        var jdbc = new JdbcTemplate(datasource);
        var manager = new DataSourceTransactionManager(datasource);
        var settings = new AssetStorageProperties();
        settings.setMaxFileBytes(16);
        settings.setUserQuotaBytes(64);
        spaces = new SharedSpaceService(jdbc,manager,new UserAssetService(jdbc,manager,storage,settings),settings);
        id = spaces.create(tenant,"Team files",16);
    }

    @Test
    void sharingRequiresTenantAndExplicitMembershipAndRevocationIsEffective() {
        spaces.assign(tenant,id,"alice","READER");
        spaces.assign(tenant,id,"bob","EDITOR");
        assertThat(spaces.list(tenant,"alice",false)).extracting(SharedSpaceService.Space::id).containsExactly(id);
        assertThat(spaces.list("company-b","alice",false)).isEmpty();
        assertThatThrownBy(() -> spaces.files("company-b",id,"alice",true,false,1)).hasMessageContaining("404");
        assertThatThrownBy(() -> spaces.upload(tenant,id,"alice",false,"example.csv",data)).hasMessageContaining("403");
        spaces.upload(tenant,id,"bob",false,"example.csv",data);
        String file = spaces.files(tenant,id,"alice",false,false,1).get(0).id();
        assertThat(spaces.download(tenant,id,"alice",false,file).bytes()).isEqualTo(data);
        spaces.assign(tenant,id,"alice",null);
        assertThatThrownBy(() -> spaces.download(tenant,id,"alice",false,file)).hasMessageContaining("404");
        spaces.update(tenant,id,"Team files",16,true);
        assertThat(spaces.list(tenant,"bob",false)).isEmpty();
    }

    @Test
    void transactionsHideFailedPublicationAndRecycleKeepsOriginalVersionAndQuota() {
        storage.fail = true;
        assertThatThrownBy(() -> spaces.upload(tenant,id,"admin",true,"one.csv",data)).hasMessageContaining("outage");
        assertThat(spaces.list(tenant,"admin",true).get(0).usedBytes()).isZero();
        storage.fail = false;
        spaces.upload(tenant,id,"admin",true,"one.csv",data);
        spaces.upload(tenant,id,"admin",true,"one.csv",data);
        var file = spaces.files(tenant,id,"admin",true,false,1).get(0);
        assertThat(spaces.list(tenant,"admin",true).get(0).usedBytes()).isEqualTo(data.length);
        spaces.trash(tenant,id,"admin",true,file.id(),false);
        assertThat(spaces.files(tenant,id,"admin",true,false,1)).isEmpty();
        assertThat(spaces.files(tenant,id,"admin",true,true,1)).extracting(SharedSpaceService.File::id).containsExactly(file.id());
        assertThatThrownBy(() -> spaces.download(tenant,id,"admin",true,file.id())).hasMessageContaining("404");
        spaces.trash(tenant,id,"admin",true,file.id(),true);
        assertThat(spaces.download(tenant,id,"admin",true,file.id()).bytes()).isEqualTo(data);
        assertThat(spaces.list(tenant,"admin",true).get(0).usedBytes()).isEqualTo(data.length);
    }

    @Test
    void quotaCannotShrinkBelowStoredBytesAndPersonalAllocationIsIndependent() {
        spaces.upload(tenant,id,"admin",true,"one.csv",new byte[16]);
        assertThatThrownBy(() -> spaces.upload(tenant,id,"admin",true,"two.csv",data)).hasMessageContaining("507");
        spaces.update(tenant,id,"Team files",32,false);
        spaces.upload(tenant,id,"admin",true,"two.csv",data);
        assertThatThrownBy(() -> spaces.update(tenant,id,"Uncommitted name",16,false)).hasMessageContaining("409");
        assertThat(spaces.list(tenant,"admin",true).get(0).name()).isEqualTo("Team files");
        assertThat(spaces.personalQuota(tenant,"alice",96L).quotaBytes()).isEqualTo(96);
        assertThat(spaces.personalQuota("company-b","alice",null).quotaBytes()).isEqualTo(64);
    }
}
