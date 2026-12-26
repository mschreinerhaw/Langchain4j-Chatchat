package com.chatchat.api.assets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.InputStream;
import java.util.List;
import io.minio.MinioClient;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class SiloBucketFilesTest {
    @Test void rejectTraversalAndProtectedKeysBeforeStorageAccess() {
        var client=mock(MinioClient.class);
        var files=new SiloBucketFiles(client,new AssetStorageProperties(),"tenant");
        for(String bad:List.of("",".","/abc","a/../file","a//file","../file","a\\x","a/%252e%252e/b","a/./b","abc\n"))
            assertThrows(ResponseStatusException.class,()->SiloBucketFiles.path(bad,false));
        for(String path:List.of("users","users/owner/tasks/1","users/owner/documents/1")){
            assertThrows(ResponseStatusException.class,()->files.put(path,"",InputStream.nullInputStream(),0,false));
            assertThrows(ResponseStatusException.class,()->files.read(path,"0".repeat(32)));
            assertThrows(ResponseStatusException.class,()->files.remove(new SiloBucketFiles.Change(path,"0".repeat(32),null)));
        }
        assertThrows(ResponseStatusException.class,()->files.remove(new SiloBucketFiles.Change("",null,null)));
        assertThrows(ResponseStatusException.class,()->files.remove(new SiloBucketFiles.Change("test.txt","",null)));
        assertThrows(ResponseStatusException.class,()->files.rename(new SiloBucketFiles.Change("test.txt","0".repeat(32),"a/b")));
        for(int invalid:List.of(-1,0,101))
            assertThrows(ResponseStatusException.class,()->files.list("","",invalid));
        assertThrows(ResponseStatusException.class,()->files.list("","outside/item",20));
        verifyNoInteractions(client);
    }
    @Test void allowRootAndUnicodeNames(){
        assertEquals("",SiloBucketFiles.path("",true));
        assertEquals("报表 1/收盘.txt",SiloBucketFiles.path("报表 1/收盘.txt",false));
        assertFalse(SiloBucketFiles.managed("users2/report"));
    }
}
