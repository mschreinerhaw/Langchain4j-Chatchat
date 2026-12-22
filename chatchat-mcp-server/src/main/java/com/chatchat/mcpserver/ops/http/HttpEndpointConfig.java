package com.chatchat.mcpserver.ops.http;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Getter
@Setter
@Entity
@Table(name = "mcp_ops_http_endpoint")
public class HttpEndpointConfig {

    @Id
    @Column(length = 64)
    private String id;

    @Column(length = 200)
    private String name;

    @Column(unique = true, length = 128)
    private String toolName;

    @Column(length = 200)
    private String title;

    @Column(length = 1200)
    private String description;

    @Column(length = 64)
    private String categoryId;

    @Column(nullable = false, length = 16)
    private String method = "GET";

    @Column(nullable = false, length = 2000)
    private String urlTemplate;
    @Column(length = org.hibernate.Length.LONG32)
    private String headersJson;
    @Column(length = org.hibernate.Length.LONG32)
    private String bodyTemplate;
    @Column(length = org.hibernate.Length.LONG32)
    private String sessionConfigJson;
    @Column(length = org.hibernate.Length.LONG32)
    private String inputSchemaJson;
    @Column(length = org.hibernate.Length.LONG32)
    private String outputSchemaJson;
    @Column(length = org.hibernate.Length.LONG32)
    private String capabilitySpecJson;
    @Column(length = org.hibernate.Length.LONG32)
    private String dependencySpecJson;
    @Column(length = org.hibernate.Length.LONG32)
    private String governanceJson;

    @Column(nullable = false)
    private boolean enabled = false;

    @Column(nullable = false, length = 32)
    private String environment = "DEV";

    @Column(length = 32)
    private String technicalType = HttpEndpointTechnicalType.HTTP.name();

    @Column(nullable = false)
    private boolean sharedGateway = false;

    @Column(length = 80)
    private String category = "business_api";

    @Column(length = 1000)
    private String tags;
    @Column(length = org.hibernate.Length.LONG32)
    private String routingLabelsJson;
    @Column(length = org.hibernate.Length.LONG32)
    private String capabilitiesJson;

    @Transient
    private List<String> routingLabels = new ArrayList<>();

    @Transient
    private List<String> capabilities = new ArrayList<>();

    @Column(nullable = false, length = 32)
    private String runtimeAction = "readonly";

    @Column(nullable = false)
    private int timeoutMs = 10000;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = UUID.randomUUID().toString();
        }
        Instant now = Instant.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() {
        updatedAt = Instant.now();
    }

    @PostLoad
    public void applyTechnicalTypeDefault() {
        if (technicalType == null || technicalType.isBlank()) {
            boolean livedata = tags != null && List.of(tags.toLowerCase(Locale.ROOT).split("[,;\\s]+"))
                .contains("livedata");
            technicalType = livedata
                ? HttpEndpointTechnicalType.MICROSERVICE.name()
                : HttpEndpointTechnicalType.HTTP.name();
        }
    }
}
