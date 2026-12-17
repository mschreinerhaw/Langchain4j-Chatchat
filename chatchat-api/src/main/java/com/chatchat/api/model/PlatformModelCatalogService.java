package com.chatchat.api.model;

import com.chatchat.common.config.ModelCatalogOverride;
import com.chatchat.common.runtime.coding.CodingEngineType;
import com.chatchat.common.config.ModelsConfig;
import com.chatchat.common.security.InternalSecretCipher;
import com.chatchat.knowledgebase.search.config.SearchProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Database-backed model catalog. Secrets are encrypted at rest and never appear in views. */
@Service
@RequiredArgsConstructor
public class PlatformModelCatalogService implements ModelCatalogOverride, ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ModelsConfig fileConfig;
    private final SearchProperties searchProperties;
    private final Environment environment;
    private final McpModelSyncClient mcpSync;
    private volatile boolean initialized;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private PlatformInternetPolicy internetPolicy;
    @org.springframework.beans.factory.annotation.Autowired
    public void setInternetPolicy(PlatformInternetPolicy value){internetPolicy=value;}

    @Override public synchronized void run(ApplicationArguments args) { initialize(); }

    // Platform starting limits for a new chat model, using the low preset.
    private static final int DEFAULT_CONTEXT_WINDOW_TOKENS = 32768;
    private static final int DEFAULT_MAX_OUTPUT_TOKENS = 4096;

    public record ModelView(String name, String alias, String description, String type, String providerModel, String baseUrl,
                            String protocol, Integer dimension, Integer timeout, Integer maxTokens,
                            Integer maxRetries, boolean enabled, boolean defaultModel,
                            boolean hasApiKey, String source, long updatedAt,
                            boolean published, boolean pendingChanges,
                            boolean activeEnabled, boolean activeDefault, Integer requestTimeoutSeconds,
                            boolean internetSearchEnabled,String searchProviderId,List<String> searchProviderIds,ModelReasoningConfig codingReasoning,Integer contextWindowTokens, CodingEngineType codingEngine,Integer openCodeRegularTokens,Integer openCodeCompactionTokens) { }
    public record ModelDraft(String name, String alias, String description, String type, String providerModel, String baseUrl,
                             String protocol, Integer dimension, Integer timeout, Integer maxTokens,
                             Integer maxRetries, String apiKey, Boolean enabled,
                             Boolean defaultModel,
                             @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = RequestTimeoutDeserializer.class)
                             Integer requestTimeoutSeconds,Boolean internetSearchEnabled,String searchProviderId,List<String> searchProviderIds,ModelReasoningConfig codingReasoning,Integer contextWindowTokens, CodingEngineType codingEngine,Integer openCodeRegularTokens,Integer openCodeCompactionTokens) {
        public ModelDraft(String name, String alias, String description, String type, String providerModel, String baseUrl,
                             String protocol, Integer dimension, Integer timeout, Integer maxTokens,
                             Integer maxRetries, String apiKey, Boolean enabled,
                             Boolean defaultModel,
                             @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = RequestTimeoutDeserializer.class)
                             Integer requestTimeoutSeconds,Boolean internetSearchEnabled,String searchProviderId,List<String> searchProviderIds,ModelReasoningConfig codingReasoning,Integer contextWindowTokens, CodingEngineType codingEngine) {
            this(name, alias, description, type, providerModel, baseUrl, protocol, dimension, timeout, maxTokens, maxRetries, apiKey, enabled, defaultModel, requestTimeoutSeconds, internetSearchEnabled, searchProviderId, searchProviderIds, codingReasoning, contextWindowTokens, codingEngine,null,null);
        }
        public ModelDraft(String name,String alias,String description,String type,String providerModel,String baseUrl,
                String protocol,Integer dimension,Integer timeout,Integer maxTokens,Integer maxRetries,String apiKey,
                Boolean enabled,Boolean defaultModel,Integer requestTimeoutSeconds,Boolean internetSearchEnabled,
                String searchProviderId,List<String> searchProviderIds,ModelReasoningConfig codingReasoning,Integer contextWindowTokens){
            this(name,alias,description,type,providerModel,baseUrl,protocol,dimension,timeout,maxTokens,maxRetries,apiKey,
                enabled,defaultModel,requestTimeoutSeconds,internetSearchEnabled,searchProviderId,searchProviderIds,
                codingReasoning,contextWindowTokens,null);
        }
        public ModelDraft(String name,String alias,String description,String type,String providerModel,String baseUrl,
                String protocol,Integer dimension,Integer timeout,Integer maxTokens,Integer maxRetries,String apiKey,
                Boolean enabled,Boolean defaultModel,Integer requestTimeoutSeconds,Boolean internetSearchEnabled,
                String searchProviderId,List<String> searchProviderIds,ModelReasoningConfig codingReasoning){
            this(name,alias,description,type,providerModel,baseUrl,protocol,dimension,timeout,maxTokens,maxRetries,apiKey,
                enabled,defaultModel,requestTimeoutSeconds,internetSearchEnabled,searchProviderId,searchProviderIds,codingReasoning,null);
        }
        public ModelDraft(String name,String alias,String description,String type,String providerModel,String baseUrl,
                String protocol,Integer dimension,Integer timeout,Integer maxTokens,Integer maxRetries,String apiKey,
                Boolean enabled,Boolean defaultModel,Integer requestTimeoutSeconds,Boolean internetSearchEnabled,String searchProviderId,List<String> searchProviderIds){
            this(name,alias,description,type,providerModel,baseUrl,protocol,dimension,timeout,maxTokens,maxRetries,apiKey,enabled,defaultModel,requestTimeoutSeconds,internetSearchEnabled,searchProviderId,searchProviderIds,null);
        }
        public ModelDraft(String name,String alias,String description,String type,String providerModel,String baseUrl,
                String protocol,Integer dimension,Integer timeout,Integer maxTokens,Integer maxRetries,String apiKey,
                Boolean enabled,Boolean defaultModel,Integer requestTimeoutSeconds,Boolean internetSearchEnabled,String searchProviderId){
            this(name,alias,description,type,providerModel,baseUrl,protocol,dimension,timeout,maxTokens,maxRetries,apiKey,enabled,defaultModel,requestTimeoutSeconds,internetSearchEnabled,searchProviderId,null);
        }
        public ModelDraft {
            requestTimeoutSeconds = ModelsConfig.ModelConnectionConfig.effectiveRequestTimeoutSeconds(requestTimeoutSeconds);
            if(contextWindowTokens!=null&&(contextWindowTokens<=0||maxTokens!=null&&maxTokens>=contextWindowTokens))
                throw new IllegalArgumentException("Model context window must be positive and exceed the maximum output");
        }
        public ModelDraft(String name,String alias,String description,String type,String providerModel,String baseUrl,
                String protocol,Integer dimension,Integer timeout,Integer maxTokens,Integer maxRetries,String apiKey,
                Boolean enabled,Boolean defaultModel,Integer requestTimeoutSeconds){
            this(name,alias,description,type,providerModel,baseUrl,protocol,dimension,timeout,maxTokens,maxRetries,apiKey,
                enabled,defaultModel,requestTimeoutSeconds,null,null);
        }
        public ModelDraft(String name, String alias, String description, String type, String providerModel, String baseUrl,
                String protocol, Integer dimension, Integer timeout, Integer maxTokens, Integer maxRetries,
                String apiKey, Boolean enabled, Boolean defaultModel) {
            this(name, alias, description, type, providerModel, baseUrl, protocol, dimension, timeout,
                maxTokens, maxRetries, apiKey, enabled, defaultModel, null);
        }
    }

    public static final class RequestTimeoutDeserializer extends com.fasterxml.jackson.databind.JsonDeserializer<Integer> {
        @Override public Integer deserialize(com.fasterxml.jackson.core.JsonParser parser,
                com.fasterxml.jackson.databind.DeserializationContext context) throws java.io.IOException {
            if (parser.currentToken() != com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_INT)
                throw com.fasterxml.jackson.databind.JsonMappingException.from(parser, "requestTimeoutSeconds must be an integer");
            return ModelsConfig.ModelConnectionConfig.effectiveRequestTimeoutSeconds(parser.getIntValue());
        }
    }

    public synchronized List<ModelView> list() {
        initialize();
        return jdbc.query("SELECT name,alias,description,model_type,provider_model,base_url,protocol,dimension,timeout,request_timeout_seconds,"
                + "max_tokens,max_retries,coding_reasoning,context_window_tokens,coding_engine,opencode_regular_tokens,opencode_compaction_tokens,"
                + "enabled,is_default,api_key_cipher,source,updated_at,"
                + "(SELECT COUNT(*) FROM platform_model_publication p WHERE p.model_type=platform_model_config.model_type"
                + " AND p.name=platform_model_config.name) AS publication_count,"
                + "(SELECT p.published_at FROM platform_model_publication p WHERE p.model_type=platform_model_config.model_type"
                + " AND p.name=platform_model_config.name) AS published_at,"
                + "(SELECT p.enabled FROM platform_model_publication p WHERE p.model_type=platform_model_config.model_type"
                + " AND p.name=platform_model_config.name) AS active_enabled,"
                + "(SELECT p.is_default FROM platform_model_publication p WHERE p.model_type=platform_model_config.model_type"
                + " AND p.name=platform_model_config.name) AS active_default FROM platform_model_config "
                + "ORDER BY model_type,is_default DESC,updated_at DESC",
            (rs, row) -> new ModelView(rs.getString("name"), rs.getString("alias"),
                rs.getString("description"), rs.getString("model_type"),
                rs.getString("provider_model"), rs.getString("base_url"), rs.getString("protocol"),
                (Integer) rs.getObject("dimension"), (Integer) rs.getObject("timeout"),
                (Integer) rs.getObject("max_tokens"), (Integer) rs.getObject("max_retries"),
                rs.getBoolean("enabled"),
                rs.getBoolean("is_default"), rs.getString("api_key_cipher") != null,
                rs.getString("source"), rs.getLong("updated_at"),
                rs.getInt("publication_count") > 0,
                rs.getObject("published_at") != null && rs.getLong("updated_at") > rs.getLong("published_at"),
                rs.getBoolean("active_enabled"), rs.getBoolean("active_default"),
                rs.getInt("request_timeout_seconds"),internetPolicy!=null&&"chat".equals(rs.getString("model_type"))&&internetPolicy.read(rs.getString("name")).enabled(),
                internetPolicy==null||!"chat".equals(rs.getString("model_type"))?null:internetPolicy.read(rs.getString("name")).providerId(),
                internetPolicy==null||!"chat".equals(rs.getString("model_type"))?List.of():internetPolicy.read(rs.getString("name")).providerIds(),decodeReasoning(rs.getString("coding_reasoning")),(Integer)rs.getObject("context_window_tokens"),
                "chat".equals(rs.getString("model_type")) ? CodingEngineType.OPENCODE : null,
                (Integer)rs.getObject("opencode_regular_tokens"), (Integer)rs.getObject("opencode_compaction_tokens")));
    }

    private record SavedModelSettings(String cipher, Integer contextWindow, Integer maxOutput, String engine) { }

    @Transactional
    public synchronized ModelView save(ModelDraft draft) {
        initialize();
        String name = required(draft == null ? null : draft.name(), "name");
        String type = normalizeType(draft.type());
        if (!"chat".equals(type) && draft.codingEngine() == CodingEngineType.OPENCODE)
            throw new IllegalArgumentException("Coding Agent engines require a chat model");
        if(internetPolicy!=null){
            if(!"chat".equals(type)&&Boolean.TRUE.equals(draft.internetSearchEnabled()))throw new IllegalArgumentException("Internet search requires a chat model");
            if("chat".equals(type))internetPolicy.save(name,draft.internetSearchEnabled(),draft.searchProviderId(),draft.searchProviderIds());
        }
        int requestTimeoutSeconds = ModelsConfig.ModelConnectionConfig.effectiveRequestTimeoutSeconds(draft.requestTimeoutSeconds());
        if ("embedding".equals(type) && requestTimeoutSeconds == -1) {
            throw new IllegalArgumentException("Embedding request timeout must be positive");
        }
        String url = required(draft.baseUrl(), "baseUrl");
        validateUrl(url);
        if ("embedding".equals(type) && !com.chatchat.common.retrieval.embedding.EmbeddingSpace.acceptsEndpoint(url)) {
            throw new IllegalArgumentException("Embedding requires a dedicated HTTP endpoint");
        }
        var reasoning = draft.codingReasoning();
        if (reasoning != null && reasoning.enabled() && (!"chat".equals(type)
                || com.chatchat.agents.model.ModelEndpoint.resolve(url, text(draft.protocol(),"auto")).protocol()
                    != com.chatchat.agents.model.ModelEndpoint.Protocol.OPENAI))
            throw new IllegalArgumentException("Coding reasoning requires an OpenAI-compatible chat model");
        if ("embedding".equals(type) && (draft.dimension() == null || draft.dimension() <= 0)) {
            throw new IllegalArgumentException("Embedding dimension must be positive");
        }
        Integer dimension = "embedding".equals(type) ? draft.dimension() : null;
        var previous = jdbc.query("SELECT api_key_cipher, context_window_tokens, max_tokens, coding_engine "
                + "FROM platform_model_config WHERE model_type=? AND name=?",
            rs -> rs.next() ? new SavedModelSettings(rs.getString(1), rs.getObject(2, Integer.class),
                rs.getObject(3, Integer.class), rs.getString(4)) : null, type, name);
        Integer contextWindow = draft.contextWindowTokens();
        Integer maxOutput = draft.maxTokens();
        CodingEngineType engine = draft.codingEngine();
        if ("chat".equals(type)) {
            if (engine == CodingEngineType.CLINE)
                throw new IllegalArgumentException("Cline is retired. Use OpenCode.");
            engine = CodingEngineType.OPENCODE;
            if (previous != null) {
                if (contextWindow == null) contextWindow = previous.contextWindow();
                if (maxOutput == null) maxOutput = previous.maxOutput();
            }
            if (contextWindow == null) {
                var fileModel = fileConfig.getChatModels().get(name);
                contextWindow = fileModel == null ? null : fileModel.getContextWindowTokens();
            }
            if (contextWindow == null) contextWindow = DEFAULT_CONTEXT_WINDOW_TOKENS;
            if (maxOutput == null || (maxOutput == -1 && engine == CodingEngineType.OPENCODE))
                maxOutput = Math.min(DEFAULT_MAX_OUTPUT_TOKENS, contextWindow / 2);
            for (Integer cap : new Integer[]{draft.openCodeRegularTokens(), draft.openCodeCompactionTokens()}) {
                if (cap != null && (cap < 1 || maxOutput == null || cap > maxOutput))
                    throw new IllegalArgumentException("OpenCode 分阶段输出上限必须为正整数，且不能超过模型最大输出 Token");
            }
            if (contextWindow < 2 || maxOutput == 0 || maxOutput < -1 || maxOutput >= contextWindow)
                throw new IllegalArgumentException("上下文窗口必须大于最大输出 Token");
        }
        String cipher = draft.apiKey() == null || draft.apiKey().isBlank()
            ? previous == null ? null : previous.cipher() : InternalSecretCipher.encrypt(draft.apiKey().trim(), cryptoKey());
        boolean makeDefault = Boolean.TRUE.equals(draft.defaultModel());
        if (makeDefault && Boolean.FALSE.equals(draft.enabled())) {
            throw new IllegalArgumentException("Disabled model cannot be the default");
        }
        long now = System.currentTimeMillis();
        Long publishedAt = jdbc.queryForObject("SELECT MAX(published_at) FROM platform_model_publication "
            + "WHERE model_type=?", Long.class, type);
        if (publishedAt != null) now = Math.max(now, publishedAt + 1);
        if (makeDefault) jdbc.update("UPDATE platform_model_config SET is_default=FALSE,"
            + "source='user',updated_at=? WHERE model_type=? AND is_default=TRUE AND name<>?", now, type, name);
        int updated = jdbc.update("UPDATE platform_model_config SET alias=?,description=?,provider_model=?,base_url=?,protocol=?,"
                + "dimension=?,timeout=?,request_timeout_seconds=?,max_tokens=?,max_retries=?,api_key_cipher=?,enabled=?,is_default=?,"
                + "source='user',updated_at=? "
                + "WHERE model_type=? AND name=?",
            optionalText(draft.alias()), optionalText(draft.description()),
            text(draft.providerModel(), name), url, text(draft.protocol(), "auto"), dimension,
            draft.timeout(), requestTimeoutSeconds, maxOutput, draft.maxRetries(),
            cipher, !Boolean.FALSE.equals(draft.enabled()), makeDefault, now, type, name);
        if (updated == 0) {
            jdbc.update("INSERT INTO platform_model_config (model_type,name,alias,description,provider_model,base_url,protocol,"
                    + "dimension,timeout,request_timeout_seconds,max_tokens,max_retries,api_key_cipher,enabled,is_default,source,updated_at) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                type, name, optionalText(draft.alias()), optionalText(draft.description()),
                text(draft.providerModel(), name), url, text(draft.protocol(), "auto"),
                dimension, draft.timeout(), requestTimeoutSeconds, maxOutput, draft.maxRetries(), cipher,
                !Boolean.FALSE.equals(draft.enabled()), makeDefault,
                "user", now);
        }
        if ("chat".equals(type))
            jdbc.update("UPDATE platform_model_config SET context_window_tokens=?,coding_engine=?,opencode_regular_tokens=?,opencode_compaction_tokens=? WHERE model_type=? AND name=?",
                contextWindow, engine.name(), draft.openCodeRegularTokens(), draft.openCodeCompactionTokens(), type, name);
        if (reasoning != null)
            jdbc.update("UPDATE platform_model_config SET coding_reasoning=? WHERE model_type=? AND name=?",
                encodeReasoning(reasoning),type,name);
        return list().stream().filter(row -> type.equals(row.type()) && name.equals(row.name()))
            .findFirst().orElseThrow();
    }

    @Transactional
    public synchronized ModelView publish(String type, String name) {
        initialize();
        type = normalizeType(type);
        List<Map<String, Object>> drafts = jdbc.queryForList(
            "SELECT * FROM platform_model_config WHERE model_type=? AND name=?", type, name);
        if (drafts.isEmpty()) throw new IllegalArgumentException("Model not found: " + name);
        Map<String, Object> draft = drafts.get(0);
        Integer activeDefaultCount = jdbc.queryForObject("SELECT COUNT(*) FROM platform_model_publication "
            + "WHERE model_type=? AND enabled=TRUE AND is_default=TRUE", Integer.class, type);
        if (Boolean.TRUE.equals(draft.get("enabled")) && (activeDefaultCount == null || activeDefaultCount == 0)) {
            jdbc.update("UPDATE platform_model_config SET is_default=TRUE WHERE model_type=? AND name=?", type, name);
            draft = jdbc.queryForMap("SELECT * FROM platform_model_config WHERE model_type=? AND name=?", type, name);
        }
        if ("embedding".equals(type)) {
            List<Map<String, Object>> candidate = jdbc.queryForList(
                "SELECT name,provider_model,base_url,dimension,request_timeout_seconds,api_key_cipher,enabled,is_default "
                    + "FROM platform_model_publication WHERE model_type='embedding' AND name<>?", name);
            candidate.add(draft);
            mcpSync.synchronize(candidate.stream().map(row -> new McpModelSyncClient.EmbeddingModel(
                (String) row.get("name"), (String) row.get("provider_model"),
                (String) row.get("base_url"), ((Number) row.get("dimension")).intValue(),
                ((Number) row.get("request_timeout_seconds")).intValue() * 1000,
                decrypt((String) row.get("api_key_cipher")),
                Boolean.TRUE.equals(row.get("enabled")),
                Boolean.TRUE.equals(row.get("is_default")))).toList(),
                Boolean.TRUE.equals(draft.get("is_default")) ? name : null);
        }
        if (Boolean.TRUE.equals(draft.get("is_default"))) {
            jdbc.update("UPDATE platform_model_publication SET is_default=FALSE WHERE model_type=?", type);
        }
        jdbc.update("DELETE FROM platform_model_publication WHERE model_type=? AND name=?", type, name);
        jdbc.update("INSERT INTO platform_model_publication "
                + "(model_type,name,provider_model,base_url,protocol,dimension,timeout,request_timeout_seconds,max_tokens,max_retries,"
                + "api_key_cipher,enabled,is_default,source,published_at,coding_reasoning,context_window_tokens,coding_engine,opencode_regular_tokens,opencode_compaction_tokens) "
                + "SELECT model_type,name,provider_model,base_url,protocol,dimension,timeout,request_timeout_seconds,max_tokens,max_retries,"
                + "api_key_cipher,enabled,is_default,source,?,coding_reasoning,context_window_tokens,coding_engine,opencode_regular_tokens,opencode_compaction_tokens FROM platform_model_config WHERE model_type=? AND name=?",
            System.currentTimeMillis(), type, name);
        ensureDefault(type);
        if ("embedding".equals(type)) applyEmbeddingAfterCommit();
        String publishedType = type;
        return list().stream().filter(row -> publishedType.equals(row.type()) && name.equals(row.name()))
            .findFirst().orElseThrow();
    }

    @Transactional
    public synchronized void setDefault(String type, String name) {
        initialize();
        type = normalizeType(type);
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM platform_model_config WHERE model_type=? "
            + "AND name=? AND enabled=TRUE", Integer.class, type, name);
        if (exists == null || exists == 0) throw new IllegalArgumentException("Enabled model not found: " + name);
        long now = System.currentTimeMillis();
        Long publishedAt = jdbc.queryForObject("SELECT MAX(published_at) FROM platform_model_publication "
            + "WHERE model_type=?", Long.class, type);
        if (publishedAt != null) now = Math.max(now, publishedAt + 1);
        jdbc.update("UPDATE platform_model_config SET is_default=FALSE,source='user',updated_at=? "
            + "WHERE model_type=? AND is_default=TRUE AND name<>?", now, type, name);
        int changed = jdbc.update("UPDATE platform_model_config SET is_default=TRUE,source='user',updated_at=? "
            + "WHERE model_type=? AND name=? AND enabled=TRUE", now, type, name);
        if (changed == 0) throw new IllegalStateException("Default model update failed");
        // The selected default becomes active only when its draft is published.
    }

    @Transactional
    public synchronized void delete(String type, String name) {
        initialize();
        type = normalizeType(type);
        if ("embedding".equals(type)) {
            Integer published = jdbc.queryForObject("SELECT COUNT(*) FROM platform_model_publication "
                + "WHERE model_type=? AND name=?", Integer.class, type, name);
            if (published != null && published > 0) {
                List<McpModelSyncClient.EmbeddingModel> remaining = jdbc.query(
                    "SELECT name,provider_model,base_url,dimension,request_timeout_seconds,api_key_cipher,enabled,is_default "
                        + "FROM platform_model_publication WHERE model_type='embedding' AND name<>?",
                    (rs, row) -> new McpModelSyncClient.EmbeddingModel(
                        rs.getString("name"), rs.getString("provider_model"), rs.getString("base_url"),
                        rs.getInt("dimension"), rs.getInt("request_timeout_seconds") * 1000,
                        decrypt(rs.getString("api_key_cipher")), rs.getBoolean("enabled"),
                        rs.getBoolean("is_default")), name);
                mcpSync.synchronize(remaining, null);
            }
        }
        jdbc.update("DELETE FROM platform_model_config WHERE model_type=? AND name=?", type, name);
        jdbc.update("DELETE FROM platform_model_publication WHERE model_type=? AND name=?", type, name);
        if("chat".equals(type)&&internetPolicy!=null)internetPolicy.save(name,false,null);
        ensureDefault(type);
        if ("embedding".equals(type)) applyEmbeddingAfterCommit();
    }

    @Override public synchronized String defaultChatModel() {
        initialize();
        List<String> names = jdbc.query("SELECT name FROM platform_model_publication WHERE model_type='chat' "
            + "AND enabled=TRUE ORDER BY is_default DESC,published_at DESC", (rs, row) -> rs.getString(1));
        return names.isEmpty() ? null : names.get(0);
    }

    @Override public synchronized boolean hasChatModels() {
        initialize();
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM platform_model_publication WHERE model_type='chat'",
            Integer.class);
        return count != null && count > 0;
    }

    @Override public synchronized List<String> chatModelNames() {
        initialize();
        return jdbc.query("SELECT name FROM platform_model_publication WHERE model_type='chat' AND enabled=TRUE "
            + "ORDER BY is_default DESC,published_at DESC", (rs, row) -> rs.getString(1));
    }

    @Override public synchronized ModelsConfig.ResolvedModelConnection resolveChatModel(String name) {
        initialize();
        List<ModelsConfig.ResolvedModelConnection> matches = jdbc.query(
            "SELECT name,provider_model,base_url,protocol,timeout,request_timeout_seconds,max_tokens,max_retries,api_key_cipher,context_window_tokens,coding_engine,opencode_regular_tokens,opencode_compaction_tokens "
                + "FROM platform_model_publication "
                + "WHERE model_type='chat' AND enabled=TRUE AND (LOWER(name)=LOWER(?) "
                + "OR LOWER(provider_model)=LOWER(?)) ORDER BY CASE WHEN LOWER(name)=LOWER(?) THEN 0 ELSE 1 END, published_at DESC",
            (rs, row) -> {
                ModelsConfig.ModelConnectionConfig config = new ModelsConfig.ModelConnectionConfig();
                config.setModelName(rs.getString("provider_model"));
                config.setBaseUrl(rs.getString("base_url"));
                config.setProtocol(rs.getString("protocol"));
                config.setRequestTimeoutSeconds(rs.getInt("request_timeout_seconds"));
                if (rs.getObject("max_tokens") != null) config.setMaxTokens(rs.getInt("max_tokens"));
                if (rs.getObject("max_retries") != null) config.setMaxRetries(rs.getInt("max_retries"));
                config.setApiKey(decrypt(rs.getString("api_key_cipher")));
                config.setCodingEngine(CodingEngineType.OPENCODE);
                if (Integer.valueOf(-1).equals(rs.getObject("max_tokens"))) {
                    Integer window = (Integer)rs.getObject("context_window_tokens");
                    config.setMaxTokens(Math.min(DEFAULT_MAX_OUTPUT_TOKENS,(window == null ? DEFAULT_CONTEXT_WINDOW_TOKENS : window)/2));
                }
                config.setOpenCodeRegularTokens((Integer)rs.getObject("opencode_regular_tokens"));
                config.setOpenCodeCompactionTokens((Integer)rs.getObject("opencode_compaction_tokens"));
                config.setContextWindowTokens((Integer)rs.getObject("context_window_tokens"));
                ModelsConfig.ResolvedModelConnection fileMatch =
                    fileConfig.resolveChatModelConnection(rs.getString("name"));
                if (fileMatch != null && fileMatch.config() != null) {
                    config.setProxy(fileMatch.config().getProxy());
                    // Deployment-side transport/window metadata is not a business plan.
                    // Published credentials, model identity and total deadline stay authoritative.
                    if(config.getContextWindowTokens()==null)config.setContextWindowTokens(fileMatch.config().getContextWindowTokens());
                    config.setFirstTokenTimeoutSeconds(fileMatch.config().getFirstTokenTimeoutSeconds());
                }
                return new ModelsConfig.ResolvedModelConnection(name, rs.getString("name"), config,
                    ModelsConfig.ModelMatchType.CONFIG_KEY);
            }, name, name, name);
        return matches.isEmpty() ? null : matches.get(0);
    }

    synchronized long capabilityPublicationVersion(String name) {
        initialize();
        return jdbc.query("SELECT published_at FROM platform_model_publication WHERE model_type='chat' AND name=? AND enabled=TRUE",
            (rs, row) -> rs.getLong(1), name).stream().findFirst()
            .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "已启用的发布模型不存在"));
    }

    synchronized String capabilityProfile(String name, long publication) {
        return jdbc.query("SELECT profile_json FROM platform_model_capability_result WHERE model_name=? AND publication_version=?",
            (rs, row) -> rs.getString(1), name, publication).stream().findFirst().orElse(null);
    }

    synchronized void saveCapabilityProfile(String name, long publication, String profile) {
        if (capabilityPublicationVersion(name) != publication) {
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT, "模型已重新发布，请重新检测");
        }
        String update = "UPDATE platform_model_capability_result SET publication_version=?,profile_json=? WHERE model_name=?";
        if (jdbc.update(update, publication, profile, name) == 0) {
            try {
                jdbc.update("INSERT INTO platform_model_capability_result (model_name,publication_version,profile_json) VALUES (?,?,?)",
                    name, publication, profile);
            } catch (org.springframework.dao.DuplicateKeyException collision) {
                jdbc.update(update, publication, profile, name);
            }
        }
    }

    private void initialize() {
        if (initialized) return;
        jdbc.execute("CREATE TABLE IF NOT EXISTS platform_model_config ("
            + "model_type VARCHAR(24) NOT NULL,name VARCHAR(128) NOT NULL,"
            + "alias VARCHAR(128),description TEXT,"
            + "provider_model VARCHAR(128),base_url VARCHAR(1024) NOT NULL,protocol VARCHAR(40),"
            + "dimension INTEGER,timeout INTEGER,max_tokens INTEGER,max_retries INTEGER,api_key_cipher TEXT,"
            + "enabled BOOLEAN NOT NULL,is_default BOOLEAN NOT NULL,"
            + "source VARCHAR(24) NOT NULL,updated_at BIGINT NOT NULL,PRIMARY KEY(model_type,name))");
        addColumnIfMissing("alias", "VARCHAR(128)");
        addColumnIfMissing("description", "TEXT");
        jdbc.execute("CREATE TABLE IF NOT EXISTS platform_model_publication ("
            + "model_type VARCHAR(24) NOT NULL,name VARCHAR(128) NOT NULL,"
            + "provider_model VARCHAR(128),base_url VARCHAR(1024) NOT NULL,protocol VARCHAR(40),"
            + "dimension INTEGER,timeout INTEGER,max_tokens INTEGER,max_retries INTEGER,api_key_cipher TEXT,"
            + "enabled BOOLEAN NOT NULL,is_default BOOLEAN NOT NULL,source VARCHAR(24) NOT NULL,"
            + "published_at BIGINT NOT NULL,PRIMARY KEY(model_type,name))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS platform_model_capability_result ("
            + "model_name VARCHAR(128) PRIMARY KEY, publication_version BIGINT NOT NULL, profile_json TEXT NOT NULL)");
        for (String table : List.of("platform_model_config", "platform_model_publication")) {
            addColumnIfMissing(table, "request_timeout_seconds", "INTEGER DEFAULT 300");
            addColumnIfMissing(table, "coding_reasoning", "TEXT");
            addColumnIfMissing(table, "opencode_regular_tokens", "INTEGER");
            addColumnIfMissing(table, "opencode_compaction_tokens", "INTEGER");
            addColumnIfMissing(table, "context_window_tokens", "INTEGER");
            addColumnIfMissing(table, "coding_engine", "VARCHAR(16) DEFAULT 'OPENCODE' NOT NULL");
            jdbc.update("UPDATE " + table + " SET request_timeout_seconds=300 WHERE request_timeout_seconds IS NULL");
        }
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM platform_model_config", Integer.class);
        if (count != null && count == 0) importFileConfig();
        jdbc.update("INSERT INTO platform_model_publication "
                + "(model_type,name,provider_model,base_url,protocol,dimension,timeout,request_timeout_seconds,max_tokens,max_retries,"
                + "api_key_cipher,enabled,is_default,source,published_at) "
                + "SELECT c.model_type,c.name,c.provider_model,c.base_url,c.protocol,c.dimension,c.timeout,c.request_timeout_seconds,"
                + "c.max_tokens,c.max_retries,c.api_key_cipher,c.enabled,c.is_default,c.source,c.updated_at "
                + "FROM platform_model_config c WHERE c.source='file' AND NOT EXISTS "
                + "(SELECT 1 FROM platform_model_publication p WHERE p.model_type=c.model_type AND p.name=c.name)");
        initialized = true;
        applyEmbedding();
    }

    private void importFileConfig() {
        long now = System.currentTimeMillis();
        List<String> keys = new ArrayList<>(fileConfig.getConfiguredChatModelKeys());
        if (keys.isEmpty() && fileConfig.getDefaultChatModel() != null) {
            keys.add(fileConfig.getDefaultChatModel());
        }
        SearchProperties.OpenSearch openSearch = searchProperties.getOpenSearch();
        SearchProperties.OpenSearch.Embedding embedding = openSearch == null ? null : openSearch.getEmbedding();
        boolean hasSecret = keys.stream().map(fileConfig::resolveChatModelConnection)
            .anyMatch(item -> item != null && item.config() != null && item.config().getApiKey() != null
                && !item.config().getApiKey().isBlank());
        if (hasSecret || embedding != null && embedding.getApiKey() != null
            && !embedding.getApiKey().isBlank()) cryptoKey();
        for (String name : keys) {
            ModelsConfig.ResolvedModelConnection resolved = fileConfig.resolveChatModelConnection(name);
            if (resolved == null || resolved.config() == null || resolved.config().getBaseUrl() == null
                || resolved.config().getBaseUrl().isBlank()) continue;
            ModelsConfig.ModelConnectionConfig config = resolved.config();
            jdbc.update("INSERT INTO platform_model_config (model_type,name,provider_model,base_url,protocol,"
                    + "dimension,timeout,request_timeout_seconds,max_tokens,max_retries,api_key_cipher,enabled,is_default,source,updated_at) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                "chat", name, text(config.getModelName(), name), config.getBaseUrl(), config.getProtocol(),
                null, config.getTimeout(), ModelsConfig.ModelConnectionConfig.effectiveRequestTimeoutSeconds(config.getRequestTimeoutSeconds()), config.getMaxTokens(), config.getMaxRetries(),
                encryptIfPresent(config.getApiKey()), true,
                name.equals(fileConfig.getDefaultChatModel()), "file", now);
        }
        if (embedding != null && embedding.getModel() != null && !embedding.getModel().isBlank()
            && embedding.getEndpoint() != null && !embedding.getEndpoint().isBlank()) {
            jdbc.update("INSERT INTO platform_model_config (model_type,name,provider_model,base_url,protocol,"
                    + "dimension,timeout,request_timeout_seconds,max_tokens,max_retries,api_key_cipher,enabled,is_default,source,updated_at) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                "embedding", embedding.getModel(), embedding.getModel(), embedding.getEndpoint(), "openai",
                embedding.getDimension(), embedding.getRequestTimeoutMs(), 300, null, null,
                encryptIfPresent(embedding.getApiKey()), embedding.isEnabled(),
                true, "file", now);
        }
    }

    private void applyEmbeddingAfterCommit() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            applyEmbedding();
            return;
        }
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
                @Override public void afterCommit() { applyEmbedding(); }
            });
    }

    private synchronized void applyEmbedding() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT provider_model,base_url,api_key_cipher,dimension,request_timeout_seconds "
            + "FROM platform_model_publication WHERE model_type='embedding' AND enabled=TRUE "
            + "ORDER BY is_default DESC,published_at DESC");
        if (searchProperties.getOpenSearch() == null) return;
        var embedding = new SearchProperties.OpenSearch.Embedding();
        org.springframework.beans.BeanUtils.copyProperties(searchProperties.getOpenSearch().getEmbedding(), embedding);
        if (rows.isEmpty()) {
            embedding.setEnabled(false);
            embedding.setApiKey("");
            searchProperties.getOpenSearch().setEmbedding(embedding);
            return;
        }
        Map<String, Object> row = rows.get(0);
        embedding.setModel((String) row.get("provider_model"));
        embedding.setEndpoint((String) row.get("base_url"));
        embedding.setApiKey(decrypt((String) row.get("api_key_cipher")));
        embedding.setDimension(((Number) row.get("dimension")).intValue());
        embedding.setRequestTimeoutMs(((Number) row.get("request_timeout_seconds")).intValue() * 1000);
        embedding.setEnabled(true);
        searchProperties.getOpenSearch().setEmbedding(embedding);
    }

    private void ensureDefault(String type) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM platform_model_publication WHERE model_type=? "
            + "AND enabled=TRUE AND is_default=TRUE", Integer.class, type);
        if (count != null && count > 0) return;
        List<String> names = jdbc.query("SELECT name FROM platform_model_publication WHERE model_type=? AND enabled=TRUE "
            + "ORDER BY name ASC", (rs, row) -> rs.getString(1), type);
        if (!names.isEmpty()) jdbc.update("UPDATE platform_model_publication SET is_default=TRUE "
            + "WHERE model_type=? AND name=?", type, names.get(0));
    }

    private String encryptIfPresent(String value) {
        return value == null || value.isBlank() ? null : InternalSecretCipher.encrypt(value, cryptoKey());
    }
    private String decrypt(String value) {
        return value == null ? null : InternalSecretCipher.decryptIfNecessary(value, cryptoKey());
    }
    private String cryptoKey() {
        String explicit = environment.getProperty("chatchat.models.crypto-key", "").trim();
        if (!explicit.isBlank()) return explicit;
        String path = environment.getProperty("chatchat.internal-credential.crypto-key-file", "").trim();
        if (!path.isBlank()) {
            try { return Files.readString(Path.of(path)).trim(); }
            catch (Exception ex) { throw new IllegalStateException("Model encryption key file is unavailable: " + path, ex); }
        }
        throw new IllegalStateException("Configure chatchat.models.crypto-key before storing model API keys");
    }
    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }
    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
    private static String optionalText(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
    public ModelReasoningConfig publishedReasoning(String name) {
        if (!initialized || name == null) return null;
        return jdbc.query("SELECT coding_reasoning FROM platform_model_publication WHERE model_type='chat' AND enabled=TRUE AND name=?",
            rs -> rs.next() ? decodeReasoning(rs.getString(1)) : null, name);
    }

    private static ModelReasoningConfig decodeReasoning(String encoded) {
        if (encoded == null) return null;
        try { return JSON.readValue(encoded,ModelReasoningConfig.class); }
        catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Invalid stored model reasoning",failure);
        }
    }

    private static String encodeReasoning(ModelReasoningConfig value) {
        try { return JSON.writeValueAsString(value); }
        catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Unable to store model reasoning",failure);
        }
    }

    private void addColumnIfMissing(String column, String type) {
        addColumnIfMissing("platform_model_config", column, type);
    }
    private void addColumnIfMissing(String table, String column, String type) {
        boolean exists = jdbc.query("SELECT * FROM " + table + " WHERE 1=0", rs -> {
            var metadata = rs.getMetaData();
            for (int index = 1; index <= metadata.getColumnCount(); index++) {
                if (column.equalsIgnoreCase(metadata.getColumnName(index))) return true;
            }
            return false;
        });
        if (!exists) jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }
    private static String normalizeType(String type) {
        String value = required(type, "type").toLowerCase(Locale.ROOT);
        if (!value.equals("chat") && !value.equals("embedding"))
            throw new IllegalArgumentException("type must be chat or embedding");
        return value;
    }
    private static void validateUrl(String url) {
        URI uri = URI.create(url);
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
            || uri.getHost() == null) throw new IllegalArgumentException("baseUrl must be an absolute HTTP URL");
    }
}
