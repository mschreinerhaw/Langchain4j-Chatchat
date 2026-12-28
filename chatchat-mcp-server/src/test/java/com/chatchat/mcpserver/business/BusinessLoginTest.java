package com.chatchat.mcpserver.business;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class BusinessLoginTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ObjectNode draft = mapper.createObjectNode().put("id","sample").put("revision",1)
        .put("url","https://example.invalid/").put("loginMode","PASSWORD")
        .put("captchaType","IMAGE").put("policy","{}").put("username","tester");
    private final BusinessStore store = new BusinessStore(null,mapper,"configured"){
        @Override public ObjectNode find(boolean template,String id){return draft.deepCopy();}
        @Override ObjectNode secret(String id){return mapper.createObjectNode().put("username","tester").put("password","stored");}
        @Override public void audit(String actor,String id,String action,String result){}
    };

    @Test void storedPasswordIsBoundToAccountPolicyAndRevision(){
        assertEquals("stored",store.testAsset(draft).at("/credentials/password").asText());
        for(String field:new String[]{"username","policy","url","revision"}){
            var changed=draft.deepCopy().put(field,switch(field){
                case "url" -> "https://other.invalid/";
                case "policy" -> "{ }";
                default -> "other";
            });
            assertThrows(ResponseStatusException.class,()->store.testAsset(changed));
        }
    }

    @Test void challengeContinuesOnlyInTestSessionAndNoPageDataLeavesBrowser() throws Exception {
        Path path=Files.createTempDirectory("login-test").resolve("test.sock");
        try(var listener=ServerSocketChannel.open(StandardProtocolFamily.UNIX)){
            listener.bind(UnixDomainSocketAddress.of(path));
            var worker=CompletableFuture.runAsync(()->{
                String owner=null;
                for(String step:new String[]{"open","login","login","close"}){
                    try(var channel=listener.accept()){
                        var input=Channels.newReader(channel,java.nio.charset.StandardCharsets.UTF_8);
                        var r=mapper.readTree(new java.io.BufferedReader(input).readLine());
                        if(owner==null)owner=r.path("owner").asText();
                        assertEquals(owner,r.path("owner").asText());
                        assertEquals(step,r.path("action").asText());
                        var response=mapper.createObjectNode().put("pageView","private");
                        if(step.equals("open"))response.put("status","LOGIN_REQUIRED");
                        else if(step.equals("close"))response.put("status","CLOSED");
                        else if(r.at("/input/verification").asText().equals("1234"))response.put("status","AUTHENTICATED");
                        else response.put("status","HUMAN_REQUIRED").put("challenge","png");
                        Channels.newOutputStream(channel).write(mapper.writeValueAsBytes(response));
                    }catch(java.io.IOException e){throw new RuntimeException(e);}
                }
            });
            var browser=new BusinessBrowser(store,mapper,null,null,path.toString());
            var initial=browser.testLogin("test",draft);
            assertEquals("png",initial.path("challenge").asText());
            var result=browser.testLogin("test",draft.deepCopy().put("ticket",initial.path("ticket").asText()).put("verification","1234"));
            assertEquals(mapper.createObjectNode().put("status","AUTHENTICATED").put("username","tester"),result);
            worker.get(5,TimeUnit.SECONDS);
        }finally{
            Files.deleteIfExists(path);
            Files.deleteIfExists(path.getParent());
        }
    }
}
