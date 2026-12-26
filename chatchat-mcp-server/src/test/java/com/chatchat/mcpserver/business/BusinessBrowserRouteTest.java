package com.chatchat.mcpserver.business;

import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class BusinessBrowserRouteTest {
    private final String socket="/run/biz/browser.sock";
    private final String routes="https://one.example=one,https://two.example:8443=two";

    @Test void exactOriginChoosesAnIsolatedWorker() {
        assertEquals(socket,BusinessBrowser.route(socket,"","https://one.example"));
        assertEquals(Path.of("/run/biz/one/browser.sock"),
            Path.of(BusinessBrowser.route(socket,routes,"https://ONE.example:443/login")));
        assertEquals(Path.of("/run/biz/two/browser.sock"),
            Path.of(BusinessBrowser.route(socket,routes,"https://two.example:8443/?t=one")));
    }

    @Test void unexpectedOriginsOrAmbiguousRoutesFailClosed() {
        for(String url:new String[]{"https://two.example","https://one.example.local","http://one.example",
            "https://someone@one.example","https://one.example:8443"})
            assertThrows(IllegalArgumentException.class,()->BusinessBrowser.route(socket,routes,url));
        for(String invalid:new String[]{"https://one.example=../one",routes+",https://one.example=other",
            routes+",https://three.example=one"})
            assertThrows(IllegalArgumentException.class,()->BusinessBrowser.route(socket,invalid,"https://one.example"));
    }
}
