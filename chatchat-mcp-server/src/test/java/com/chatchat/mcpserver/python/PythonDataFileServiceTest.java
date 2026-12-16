package com.chatchat.mcpserver.python;

import com.chatchat.common.security.InternalCredentialProperties;
import com.chatchat.common.security.InternalSecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;

class PythonDataFileServiceTest {
    @TempDir Path temp;
    @Test void preservesUsableUploadsPermissions() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        var properties = new PythonRuntimeProperties();
        properties.setDataRoot(temp.toString());
        var service = new PythonDataFileService(properties, mock(InternalCredentialProperties.class), new ObjectMapper());
        var uploads = service.uploads("tenant", "owner");
        var permissions = java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxr-x");
        Files.setPosixFilePermissions(uploads, permissions);
        assertThat(service.uploads("tenant", "owner")).isEqualTo(uploads);
        assertThat(Files.getPosixFilePermissions(uploads)).isEqualTo(permissions);
    }

    @Test void codingChunkIsImmutableAndIdempotent() throws Exception {
        PythonRuntimeProperties properties=new PythonRuntimeProperties();properties.setDataRoot(temp.toString());
        InternalCredentialProperties credentials=mock(InternalCredentialProperties.class);
        when(credentials.resolvedSecret()).thenReturn("secret");
        var service=new PythonDataFileService(properties,credentials,new ObjectMapper());
        String id="c"+"a".repeat(63);
        String name=Base64.getUrlEncoder().withoutPadding().encodeToString("input.jsonl".getBytes(StandardCharsets.UTF_8));
        byte[] original="{\"v\":1}\n".getBytes(StandardCharsets.UTF_8);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
        var first=service.store("tenant","owner",id,name,hash,InternalSecretCipher.encryptBytes(original,"secret"));
        var resumed=service.store("tenant","owner",id,name,hash,InternalSecretCipher.encryptBytes(original,"secret"));
        assertThat(resumed).isEqualTo(first);
        byte[] changed="{\"v\":2}\n".getBytes(StandardCharsets.UTF_8);
        String changedHash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(changed));
        assertThatThrownBy(()->service.store("tenant","owner",id,name,changedHash,
            InternalSecretCipher.encryptBytes(changed,"secret"))).isInstanceOf(IllegalStateException.class);
        assertThat(Path.of(first.storagePath())).hasBinaryContent(original);
    }
    @Test void storesInScopedDirectoryAndReturnsStableContainerPath()throws Exception{
        PythonRuntimeProperties properties=new PythonRuntimeProperties();properties.setDataRoot(temp.toString());
        InternalCredentialProperties credentials=mock(InternalCredentialProperties.class);when(credentials.resolvedSecret()).thenReturn("secret");
        PythonDataFileService service=new PythonDataFileService(properties,credentials,new ObjectMapper());byte[] content="name,amount\nA,12\n".getBytes(StandardCharsets.UTF_8);
        String name=Base64.getUrlEncoder().withoutPadding().encodeToString("交易.csv".getBytes(StandardCharsets.UTF_8));String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        var result=service.store("tenant_1","张三@example.com","file_1",name,hash,InternalSecretCipher.encryptBytes(content,"secret"));
        assertThat(result.pythonPath()).isEqualTo("/data/input/file_1/交易.csv");assertThat(Path.of(result.storagePath())).hasContent("name,amount\nA,12\n");
        try{assertThat(Files.getPosixFilePermissions(Path.of(result.storagePath()))).contains(PosixFilePermission.OTHERS_READ).doesNotContain(PosixFilePermission.OTHERS_WRITE);}catch(UnsupportedOperationException ignored){assertThat(Path.of(result.storagePath()).toFile().canRead()).isTrue();}
        try{assertThat(Files.getPosixFilePermissions(Path.of(result.storagePath()).getParent())).contains(PosixFilePermission.OTHERS_EXECUTE).doesNotContain(PosixFilePermission.OTHERS_WRITE);}catch(UnsupportedOperationException ignored){assertThat(Path.of(result.storagePath()).getParent().toFile().canExecute()).isTrue();}
        assertThat(service.resolveFileArguments("{\"type\":\"object\",\"properties\":{\"source_file\":{\"type\":\"FILE\"}}}",Map.of("source_file","file_1"),"tenant_1","张三@example.com")).containsEntry("source_file","/data/input/file_1/交易.csv");
        assertThat(service.resolveFileArguments("{\"type\":\"object\",\"properties\":{\"source_file\":{\"type\":\"FILE\"}}}",Map.of("source_file","/data/input/file_1/交易.csv"),"tenant_1","张三@example.com")).containsEntry("source_file","/data/input/file_1/交易.csv");
        assertThatThrownBy(()->service.resolveFileArguments("{\"type\":\"object\",\"properties\":{\"source_file\":{\"type\":\"FILE\"}}}",Map.of("source_file","/data/input/file_1/other.csv"),"tenant_1","张三@example.com")).isInstanceOf(IllegalArgumentException.class);
        assertThat(service.discover("tenant_1","张三@example.com","交易.csv",20))
            .extracting(PythonDataFileService.DataFileView::fileId).containsExactly("file_1");
        assertThat(service.discover("tenant_1","张三@example.com","请分析交易.csv文件",20))
            .extracting(PythonDataFileService.DataFileView::fileId).containsExactly("file_1");
        assertThat(service.discover("tenant_1","李四@example.com","交易.csv",20)).isEmpty();
        assertThat(InternalSecretCipher.decryptBytes(service.content("tenant_1","张三@example.com","file_1"),"secret")).isEqualTo(content);
        Path isolated = temp.resolve("operation-input").resolve("file_1");
        var snapshot = service.snapshotAuthorized("tenant_1", "张三@example.com", "file_1", isolated);
        assertThat(snapshot.sha256()).isEqualTo(hash);
        assertThat(isolated.resolve("交易.csv")).hasContent("name,amount\nA,12\n");
        assertThatThrownBy(() -> service.snapshotAuthorized("tenant_1", "other-user", "file_1", temp.resolve("wrong-user")))
                .isInstanceOf(IllegalArgumentException.class);
        service.delete("tenant_1","张三@example.com","file_1");assertThat(Path.of(result.storagePath())).doesNotExist();
        assertThat(isolated.resolve("交易.csv")).hasContent("name,amount\nA,12\n");
    }
    @Test void discoversStoredFileByFileId() throws Exception {
        PythonRuntimeProperties properties = new PythonRuntimeProperties();
        properties.setDataRoot(temp.toString());
        InternalCredentialProperties credentials = mock(InternalCredentialProperties.class);
        when(credentials.resolvedSecret()).thenReturn("secret");
        PythonDataFileService service = new PythonDataFileService(properties, credentials, new ObjectMapper());
        byte[] content = "line one\n".getBytes(StandardCharsets.UTF_8);
        String name = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("error.log".getBytes(StandardCharsets.UTF_8));
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        service.store("tenant_1", "alice", "file_error", name, hash,
            InternalSecretCipher.encryptBytes(content, "secret"));

        assertThat(service.discover("tenant_1", "alice", "file_error", 20))
            .extracting(PythonDataFileService.DataFileView::fileName).containsExactly("error.log");
    }

    @Test void rejectsHashMismatchAndPathTraversal(){
        PythonRuntimeProperties properties=new PythonRuntimeProperties();properties.setDataRoot(temp.toString());InternalCredentialProperties credentials=mock(InternalCredentialProperties.class);when(credentials.resolvedSecret()).thenReturn("secret");PythonDataFileService service=new PythonDataFileService(properties,credentials,new ObjectMapper());
        byte[] content="x".getBytes(StandardCharsets.UTF_8);String traversal=Base64.getUrlEncoder().withoutPadding().encodeToString("../x.csv".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(()->service.store("tenant","user","file",traversal,"bad",InternalSecretCipher.encryptBytes(content,"secret"))).isInstanceOf(IllegalArgumentException.class);
    }
}
