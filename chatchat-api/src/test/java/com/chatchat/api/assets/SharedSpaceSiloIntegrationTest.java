package com.chatchat.api.assets;

import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.SetBucketVersioningArgs;
import io.minio.messages.VersioningConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="SHARED_SPACE_TEST_SILO", matches=".+")
class SharedSpaceSiloIntegrationTest {
    @TempDir Path secrets;

    @Test
    void authenticatesAgainstSiloAndRetainsTheExactStoredVersionAfterRestore() throws Exception {
        String endpoint = System.getenv("SHARED_SPACE_TEST_SILO");
        String access = System.getenv("SHARED_SPACE_TEST_SILO_USER");
        String secret = System.getenv("SHARED_SPACE_TEST_SILO_PASSWORD");
        String bucket = "share-test-"+UUID.randomUUID();
        var client = MinioClient.builder().endpoint(endpoint).credentials(access,secret).build();
        assertThat(client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())).isFalse();
        client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        client.setBucketVersioning(SetBucketVersioningArgs.builder().bucket(bucket)
            .config(new VersioningConfiguration(VersioningConfiguration.Status.ENABLED,null)).build());
        var settings = new AssetStorageProperties();
        settings.setEndpoint(endpoint);
        settings.setAccessKey(access);
        settings.setSecretKey(secret);
        settings.setBucket(bucket);
        settings.setAdminAccessKeyFile(Files.writeString(secrets.resolve("admin"),access).toString());
        settings.setAdminSecretKeyFile(Files.writeString(secrets.resolve("password"),secret).toString());
        try (var silo = new SiloAssetBlobStore(settings)) {
            assertThat(silo.verifyAdministrator(settings,access,"invalid")).isFalse();
            assertThat(silo.verifyAdministrator(settings,access,secret)).isTrue();
            var source = new DriverManagerDataSource("jdbc:h2:mem:shared-silo;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
            new ResourceDatabasePopulator(new ClassPathResource("assets/schema.sql")).execute(source);
            var jdbc = new JdbcTemplate(source);
            var manager = new DataSourceTransactionManager(source);
            var service = new SharedSpaceService(jdbc,manager,new UserAssetService(jdbc,manager,silo,settings),settings);
            String id = service.create("tenant","Shared data",settings.getUserQuotaBytes());
            service.assign("tenant",id,"reader","READER");
            byte[] payload = {42,51,63};
            service.upload("tenant",id,"admin",true,"shared-data.bin",payload);
            var file = service.files("tenant",id,"reader",false,false,1).get(0);
            String lookup = "select object_version from runtime_workspace_file where id=?";
            String version = jdbc.queryForObject(lookup,String.class,file.id());
            assertThat(version).isNotBlank().isNotEqualTo("null");
            service.trash("tenant",id,"admin",true,file.id(),false);
            service.trash("tenant",id,"admin",true,file.id(),true);
            assertThat(service.download("tenant",id,"reader",false,file.id()).bytes()).isEqualTo(payload);
            assertThat(jdbc.queryForObject(lookup,String.class,file.id())).isEqualTo(version);
        }
    }
}
