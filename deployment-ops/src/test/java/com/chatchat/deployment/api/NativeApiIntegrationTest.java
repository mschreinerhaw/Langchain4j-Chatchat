package com.chatchat.deployment.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:h2:mem:native-api;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "ADMIN_PASSWORD=native-test-password"})
class NativeApiIntegrationTest {
    @Autowired TestRestTemplate client;
    @Test void realHttpLoginAuditAndPermissions() {
        assertEquals(401,client.getForEntity("/api/me",Map.class).getStatusCode().value());
        var login=client.postForEntity("/api/login",Map.of("username","admin","password","native-test-password"),Map.class);
        assertEquals(200,login.getStatusCode().value());
        String cookie=login.getHeaders().getFirst(HttpHeaders.SET_COOKIE).split(";")[0];
        HttpHeaders headers=new HttpHeaders();headers.set(HttpHeaders.COOKIE,cookie);headers.set("X-Ops-Request","1");
        var request=new HttpEntity<>(Map.of("name","Runtime entry","url","http://127.0.0.1:19300"),headers);
        assertEquals(200,client.postForEntity("/api/entries",request,Object.class).getStatusCode().value());
        assertEquals(200,client.exchange("/api/audit",HttpMethod.GET,new HttpEntity<>(headers),Object.class).getStatusCode().value());
        headers.remove("X-Ops-Request");
        var ops = "/api/platform/ros21";
        assertEquals(401,client.getForEntity(ops,Map.class).getStatusCode().value());
        assertEquals(403,client.postForEntity(ops,new HttpEntity<>(Map.of("action","inspect","confirm","inspect"),headers),Map.class).getStatusCode().value());
        HttpHeaders authorized = new HttpHeaders();
        authorized.set(HttpHeaders.COOKIE,cookie);
        authorized.set("X-Ops-Request","1");
        assertEquals(400,client.postForEntity(ops,new HttpEntity<>(Map.of("action","stop"),authorized),Map.class).getStatusCode().value());
        assertEquals(400,client.postForEntity(ops,new HttpEntity<>(Map.of("action","shell","confirm","shell"),authorized),Map.class).getStatusCode().value());
        var viewer=Map.of("username","opsreader","password","readonly-test-password","role","viewer");
        assertEquals(200,client.postForEntity("/api/users",new HttpEntity<>(viewer,authorized),Object.class).getStatusCode().value());
        var readLogin=client.postForEntity("/api/login",viewer,Map.class);
        authorized.set(HttpHeaders.COOKIE,readLogin.getHeaders().getFirst(HttpHeaders.SET_COOKIE).split(";")[0]);
        assertEquals(403,client.exchange(ops,HttpMethod.GET,new HttpEntity<>(authorized),Map.class).getStatusCode().value());
        assertEquals(403,client.postForEntity(ops,new HttpEntity<>(Map.of("action","inspect","confirm","inspect"),authorized),Map.class).getStatusCode().value());
        assertEquals(403,client.postForEntity("/api/entries",new HttpEntity<>(request.getBody(),headers),Object.class).getStatusCode().value());
        assertEquals(200,client.getForEntity("/api/health",Map.class).getStatusCode().value());
    }
}
