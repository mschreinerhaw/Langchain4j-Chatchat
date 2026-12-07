package com.chatchat.api.controller.agent;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** Static login shell only. Task data is served by authenticated Java APIs. */
@RestController
@ConditionalOnProperty(prefix="chatchat.coding",name="enabled",havingValue="true")
public class CodingMonitorPageController {
    private static final String EDITOR_POLICY = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
        + "font-src 'self'; connect-src 'self'; worker-src 'self' blob:; frame-ancestors 'self'; base-uri 'none'; form-action 'none'";
    private ResponseEntity<Resource> file(String name,String type){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff")
            .header("Content-Security-Policy","default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' blob: data:; frame-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
            .contentType(MediaType.parseMediaType(type)).body(new ClassPathResource("coding-monitor/"+name));
    }
    @GetMapping({"/monitor","/monitor/"}) public ResponseEntity<Resource> page(){return file("index.html","text/html;charset=UTF-8");}
    @GetMapping("/monitor/app.js") public ResponseEntity<Resource> script(){return file("app.js","text/javascript;charset=UTF-8");}
    @GetMapping("/monitor/workbench.js") public ResponseEntity<Resource> workbench(){return file("workbench.js","text/javascript;charset=UTF-8");}
    @GetMapping("/monitor/style.css") public ResponseEntity<Resource> style(){return file("style.css","text/css;charset=UTF-8");}
    @GetMapping("/monitor/editor.html") public ResponseEntity<Resource> editor(){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header("Content-Security-Policy",EDITOR_POLICY).header("X-Content-Type-Options","nosniff")
            .contentType(MediaType.TEXT_HTML).body(new ClassPathResource("coding-monitor/editor.html"));
    }
    @GetMapping("/monitor/editor.js") public ResponseEntity<Resource> editorScript(){return file("editor.js","text/javascript;charset=UTF-8");}
    @GetMapping("/monitor/monaco/{*asset}") public ResponseEntity<Resource> editorVendor(@PathVariable("asset") String asset){
        if(!asset.matches("(/[A-Za-z0-9_-]+)+(/?[A-Za-z0-9_.-]*)\\.(js|css|ttf)")
                ||asset.contains(".."))return ResponseEntity.notFound().build();
        var resource=new ClassPathResource("coding-monitor/monaco"+asset);
        if(!resource.exists())return ResponseEntity.notFound().build();
        String type=asset.endsWith(".js")?"text/javascript":asset.endsWith(".css")?"text/css":"font/ttf";
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(java.time.Duration.ofHours(1)))
            .header("X-Content-Type-Options","nosniff").contentType(MediaType.parseMediaType(type)).body(resource);
    }
}
