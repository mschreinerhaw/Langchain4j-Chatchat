package com.chatchat.mcpserver.business;
import java.net.URI;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class BrowserDestinationTest {
    final ObjectMapper mapper=new ObjectMapper();
    @Test void privateAndApproved(){
        var a=mapper.createObjectNode();
        var ip=URI.create("http://10.1.2.3:8080/home");
        assertThrows(ResponseStatusException.class,()->BrowserDestination.bind(ip,a,a));
        BrowserDestination.bind(ip,a.put("allowHttp",true),a);
        assertEquals("10.1.2.3",a.path("siteIp").asText());
        assertTrue(a.path("dynamicAccess").asBoolean());
        BrowserDestination.bind(URI.create("https://portal.example/app"),a,a);
        assertFalse(a.path("allowHttp").asBoolean());
    }
    @Test void rejectDangerousOrAmbiguousTargets(){
        for(String u:new String[]{"http://127.0.0.1","http://169.254.169.254","http://8.8.8.8","http://10.1.1.1:2375","https://user@10.1.1.1","https://portal.example","https://10.1.1.1:5432","https://10.1.1.1/?secret=x","https://10.001.2.3"}){
            assertThrows(ResponseStatusException.class,()->BrowserDestination.bind(URI.create(u),mapper.createObjectNode().put("allowHttp",true),mapper.createObjectNode()),u);
        }
    }

    @Test void authorizedDraftUsesOnlyDynamicSocket() throws Exception {
        var store=new BusinessStore(null,mapper,"configured");
        var draft=mapper.createObjectNode().put("url","http://192.168.1.10:8080/home")
                .put("dynamicAccess",true).put("allowHttp",true).put("loginMode","NONE")
                .put("captchaType","NONE").put("policy","{}");
        assertThrows(ResponseStatusException.class,()->store.testAsset(draft));
        var field=BusinessStore.class.getDeclaredField("dynamicSocket");
        field.setAccessible(true);
        field.set(store,"/run/dynamic-control/browser.sock");
        var asset=store.testAsset(draft).path("asset");
        assertEquals("/run/dynamic-control/browser.sock",store.worker(asset,"other",""));
        assertEquals("192.168.1.10",asset.path("siteIp").asText());
        assertThrows(ResponseStatusException.class,()->store.testAsset(draft.put("siteIp","10.1.1.1")));
    }
}
