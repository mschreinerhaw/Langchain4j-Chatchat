package com.chatchat.api.workspace;

import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.chat.conversation.model.Conversation;
import com.chatchat.chat.conversation.service.ConversationService;
import com.chatchat.enterprise.entity.workspace.WorkspaceResourceOrigin;
import com.chatchat.enterprise.repository.workspace.WorkspaceResourceOriginRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

/** Immutable creation provenance. Object access remains the central server policy. */
@Service @RequiredArgsConstructor
public class WorkspaceOriginService {
    public static final String HEADER = "X-Workspace-Id";
    public static final String LEGACY_HISTORY_WORKSPACE = "zhice";
    private final WorkspaceService workspaces;
    private final WorkspaceResourceOriginRepository origins;
    private final ConversationService conversations;
    private final ObjectAccessService access;
    private final JdbcTemplate jdbc;
    private final jakarta.persistence.EntityManager entityManager;

    /** Missing legacy UI headers see only legacy/zhice history, never all workspaces. */
    public String historyWorkspace(HttpServletRequest request) {
        if (request.getAttribute(com.chatchat.api.enterprise.OpenPageService.REQUEST_SCOPE) instanceof
                com.chatchat.api.enterprise.OpenPageService.Access scope) {
            workspaces.requireAvailable(request, scope.settings().workspace());
            return scope.settings().workspace();
        }
        String id=request.getHeader(HEADER);
        if(id==null||id.isBlank())return LEGACY_HISTORY_WORKSPACE;
        workspaces.requireAvailable(request,id);
        return id;
    }
    @Transactional
    public String prepareForWorkspace(HttpServletRequest request,String workspaceId,String sessionId) {
        workspaces.requireAvailable(request,workspaceId);
        access.requireConversation(request,sessionId,true);
        String session=conversations.ensureConversationId(access.tenant(request),sessionId,access.user(request));
        entityManager.flush();
        access.requireConversation(request,session,false);
        var previous=origins.findByTenantIdAndResourceTypeAndResourceId(access.tenant(request),"CONVERSATION",session);
        if(previous.isPresent()&&!workspaceId.equals(previous.get().getWorkspaceId()))
            throw new SecurityException("Conversation belongs to another workspace");
        if(previous.isEmpty())record(request,session,workspaceId);
        return session;
    }

    @Transactional
    public Conversation create(HttpServletRequest request, String tenant, String user, String title) {
        String source = source(request);
        var conversation = conversations.createConversation(tenant, user, title);
        record(request, conversation.getId(), source);
        return conversation;
    }
    /** Application-owned creation provenance; the caller declares its registered workspace,
     * while server identity and policy still decide authorization. Existing clients keep create(). */
    @Transactional
    public Conversation createForWorkspace(HttpServletRequest request, String workspaceId, String title) {
        workspaces.requireAvailable(request, workspaceId);
        var conversation = conversations.createConversation(access.tenant(request), access.user(request), title);
        record(request, conversation.getId(), workspaceId);
        return conversation;
    }
    @Transactional
    public Conversation createForStudio(HttpServletRequest request, String channel, String title) {
        if (!Set.of("SQL_STUDIO", "PYTHON_STUDIO").contains(channel))
            throw new IllegalArgumentException("Invalid Studio channel");
        var conversation = createForWorkspace(request, "data-science", title);
        conversations.classifyStudioConversation(access.tenant(request), conversation.getId(), access.user(request), channel);
        return conversation;
    }
    @Transactional
    public String prepare(HttpServletRequest request, String sessionId) {
        boolean existing = access.conversationExists(sessionId);
        access.requireConversation(request, sessionId, true);
        // Existing objects are authorized by their persisted owner, independent of a stale/forged UI source.
        String source = existing ? null : source(request);
        if (existing) requireBusinessOrigin(request, "CONVERSATION", sessionId);
        String session = conversations.ensureConversationId(access.tenant(request), sessionId, access.user(request));
        entityManager.flush(); // Make the persisted owner visible to the central JDBC policy in this transaction.
        access.requireConversation(request, session, false);
        if (!existing) record(request, session, source);
        return session;
    }
    private String source(HttpServletRequest request) {
        if (request.getAttribute(com.chatchat.api.enterprise.OpenPageService.REQUEST_SCOPE) instanceof
                com.chatchat.api.enterprise.OpenPageService.Access scope) {
            workspaces.requireAvailable(request, scope.settings().workspace());
            return scope.settings().workspace();
        }
        if (access.user(request) == null) return null;
        String id = request.getHeader(HEADER);
        if (id == null || id.isBlank()) return null; // Old callers remain compatible, without fabricated provenance.
        workspaces.requireAvailable(request, id);
        return id;
    }
    private void record(HttpServletRequest request, String session, String source) {
        if (source == null) return;
        var row = new WorkspaceResourceOrigin();
        row.setId(UUID.nameUUIDFromBytes((access.tenant(request) + ":CONVERSATION:" + session)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        row.setTenantId(access.tenant(request)); row.setResourceType("CONVERSATION"); row.setResourceId(session);
        row.setWorkspaceId(source); row.setCreatorUserId(access.user(request)); origins.saveAndFlush(row);
    }
    public void requireBusinessOrigin(HttpServletRequest request, String type, String id) {
        if (id == null || id.isBlank()) return;
        if (context(request, type, id).filter(origin -> BusinessWorkspaceMigration.ID.equals(origin.getWorkspaceId())).isPresent())
            workspaces.requireAvailable(request, BusinessWorkspaceMigration.ID);
    }

    public void requireBusinessHeader(HttpServletRequest request) {
        if (BusinessWorkspaceMigration.ID.equals(request.getHeader(HEADER)))
            workspaces.requireAvailable(request, BusinessWorkspaceMigration.ID);
    }

    @Transactional(readOnly = true)
    public Optional<WorkspaceResourceOrigin> context(HttpServletRequest request, String type, String id) {
        String session;
        switch (type) {
            case "CONVERSATION" -> { access.requireConversation(request, id, false); session = id; }
            case "TASK" -> {
                access.requireTask(request, id);
                session = jdbc.queryForObject("select session_id from agent_task_latest where task_id = ? and tenant_id = ?",
                    String.class, id, access.tenant(request));
            }
            case "UI_ARTIFACT" -> {
                access.requireArtifact(request, id);
                session = jdbc.queryForObject("""
                    select t.session_id from ui_artifact a join agent_task_latest t
                    on a.task_id = t.task_id and a.tenant_id = t.tenant_id
                    where a.artifact_id = ? and a.tenant_id = ?
                    """, String.class, id, access.tenant(request));
            }
            default -> throw new IllegalArgumentException("Unsupported context resource type");
        }
        return session == null ? Optional.empty() : origins.findByTenantIdAndResourceTypeAndResourceId(
            access.tenant(request), "CONVERSATION", session);
    }
}
