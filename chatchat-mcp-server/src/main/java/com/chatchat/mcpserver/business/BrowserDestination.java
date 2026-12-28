package com.chatchat.mcpserver.business;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.Base64;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Super-admin-only asset or login draft. Execution reuses the stored binding. */
final class BrowserDestination {
    static void bind(URI uri,ObjectNode input,ObjectNode asset) {
        boolean http="http".equals(uri.getScheme());
        String host=uri.getHost();
        require(host!=null && host.matches("[a-z0-9.-]+") && uri.getUserInfo()==null &&
                uri.getQuery()==null && !uri.toString().contains("\\") && (http||"https".equals(uri.getScheme())));
        int port=uri.getPort()<0?(http?80:443):uri.getPort();
        require(port<65536 && (port==80||port==443||port>=1024) &&
                !Set.of(2375,2376,2379,2380,3306,5432,6379,6443,10250,11211,27017).contains(port));
        boolean numeric=host.matches("[0-9.]+");
        String ip=input.path("siteIp").asText("").strip();
        if(ip.isEmpty()&&numeric)ip=host;
        require(!numeric||ip.equals(host));
        String[] parts=ip.split("\\.",-1);
        require(parts.length==4);
        for(String part:parts)require(part.matches("0|[1-9][0-9]{0,2}")&&Integer.parseInt(part)<=255);
        int a=Integer.parseInt(parts[0]),c=Integer.parseInt(parts[1]);
        require(a==10 || a==172&&c>=16&&c<=31 || a==192&&c==168);
        String pin=input.path("siteSpki").asText("").strip();
        if(http)require(pin.isEmpty()&&input.path("allowHttp").isBoolean()&&input.path("allowHttp").booleanValue());
        else if(!pin.isEmpty())require(pin.matches("[A-Za-z0-9+/]{43}=")&&
            Base64.getEncoder().encodeToString(Base64.getDecoder().decode(pin)).equals(pin));
        asset.put("dynamicAccess",true).put("siteIp",ip).put("siteSpki",pin).put("allowHttp",http);
    }
    private static void require(boolean ok){
        if(!ok)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid or unapproved browser destination");
    }
}
