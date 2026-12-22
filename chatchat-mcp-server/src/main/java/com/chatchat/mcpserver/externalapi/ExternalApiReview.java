package com.chatchat.mcpserver.externalapi;

import com.chatchat.mcpserver.api.registry.ApiServiceConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;

/** A read-only review is valid for one specific service and transport contract. */
@Component
@RequiredArgsConstructor
public class ExternalApiReview {
    private final JdbcTemplate db;

    public void detach(String serviceId) {
        db.update("update mcp_external_candidate set service_id=null,reviewed_revision=null where service_id=?",serviceId);
        db.update("delete from mcp_external_read_review where service_id=?",serviceId);
    }

    public boolean reviewed(ApiServiceConfig service,HttpEndpointConfig gateway) {
        if (service.getId()==null) return false;
        var saved=db.queryForList("select fingerprint from mcp_external_read_review where service_id=?",
            String.class,service.getId());
        if (saved.isEmpty()) return false;
        if (gateway==null || !gateway.isEnabled() || !saved.get(0).equals(fingerprint(service,gateway)))
            throw new SecurityException("External API contract changed since review");
        return true;
    }

    static String fingerprint(ApiServiceConfig service,HttpEndpointConfig gateway) {
        if (!gateway.getId().equals(service.getGatewayId())) throw new SecurityException("Gateway mismatch");
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            for (Object field:new Object[]{service.getId(),service.getToolName(),service.getInputSchemaJson(),
                service.getOutputSchemaJson(),gateway.getId(),gateway.getMethod(),gateway.getUrlTemplate(),
                gateway.getBodyTemplate(),gateway.getHeadersJson(),gateway.getInputSchemaJson(),gateway.getTechnicalType()}) {
                byte[] bytes=Objects.toString(field,"").getBytes(StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            if (gateway.isSharedGateway()) {
                for (Object field : new Object[]{service.getMethod(),service.getUrlTemplate(),service.getHeadersJson(),service.getBodyTemplate()}) {
                    byte[] bytes = Objects.toString(field,"").getBytes(StandardCharsets.UTF_8);
                    digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            }
            if (gateway.getSessionConfigJson() != null && !gateway.getSessionConfigJson().isBlank())
                digest.update(gateway.getSessionConfigJson().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
