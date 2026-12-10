<template>
  <section v-if="portalIframe && !authSession" class="portal-frame-status">
    <p role="status">{{ iframeError || iframeStatus }}</p>
    <button v-if="iframeError" type="button" :disabled="iframeBusy" @click="connectIframe()">重试门户登录</button>
  </section>
  <LoginView v-else-if="!authSession || (!portalIframe && portalProviderCode !== null)" :portal-provider-code="portalProviderCode"
             @login-success="handleLoginSuccess" @cancel-portal-login="cancelPortalLogin" />
  <AssistantLayout
    v-else
    :class="{ 'workspace-business': chatView === 'businessHome' }"
    :embed-layout="iframeLayout"
    :active-view="activeView"
    :active-conversation-id="activeHistoryId"
    :history-error="historyError"
    :history-has-more="historyHasMore"
    :history-loading="historyLoading"
    :history-deleting="historyDeleting"
    :history-manager-items="historyManagerItems"
    :history-manager-total="historyManagerTotal"
    :history-manager-page="historyManagerPage"
    :history-manager-page-size="historyManagerPageSize"
    :history-manager-page-count="historyManagerPageCount"
    :history-manager-loading="historyManagerLoading"
    :favorite-conversation-ids="favoriteConversationIds"
    :favorite-saving-ids="favoriteSavingIds"
    :nav-items="visibleNavItems"
    :recent-conversations="recentConversations"
    :layout-type="
      ['workspaces', 'toolPublications', 'toolCategories'].includes(activeView)
        ? 'management'
        : currentWorkspace?.layoutType || 'assistant'
    "
    :user-id="openPageCode ? authSession.user.displayName : userId"
    :open-page-account="Boolean(openPageCode)"
    @navigate="handleNavigate"
    @delete-conversation="deleteConversation"
    @delete-conversations="deleteConversations"
    @favorite-conversation="favoriteConversation"
    @refresh-history="loadConversationHistory"
    @load-more-history="loadMoreConversationHistory"
    @load-history-manager="loadHistoryManager"
    @rename-conversation="renameConversation"
    @select-conversation="selectConversation"
    @logout="handleLogout"
  >
    <template v-if="workspaceReady && chatView === 'businessHome' && canAccessView(chatView)" #workspace-navigation="{ collapsed }">
      <BusinessWorkspaceNavigation
        :panel="businessPanel" :collapsed="collapsed"
        @select="businessPanel = $event"
      />
    </template>
    <template #workspace-switcher>
      <div class="workspace-switcher" :class="{ 'is-switching': workspaceLoading }">
        <div class="workspace-switcher-heading">
          <span class="workspace-switcher-title">切换工作空间</span>
          <span class="workspace-switcher-state" role="status">{{
            workspaceLoading ? "切换中…" : "当前环境"
          }}</span>
        </div>
        <div class="workspace-switcher-options" role="group" aria-label="可用工作空间">
          <button
            v-for="workspace in workspaceItems"
            :key="workspace.workspaceId"
            type="button"
            class="workspace-switcher-option"
            :class="{ 'is-active': workspace.workspaceId === currentWorkspace?.workspaceId }"
            :data-workspace-id="workspace.workspaceId"
            :aria-pressed="workspace.workspaceId === currentWorkspace?.workspaceId"
            :disabled="workspaceLoading"
            @click="switchWorkspaceFromAccount(workspace.workspaceId, $event)"
          >
            <span class="workspace-switcher-icon"
              ><Layers3 :size="16" stroke-width="2" aria-hidden="true"
            /></span>
            <span class="workspace-switcher-name">{{ workspace.name }}</span>
            <Check
              v-if="workspace.workspaceId === currentWorkspace?.workspaceId"
              :size="16"
              stroke-width="2.2"
              aria-hidden="true"
            />
          </button>
        </div>
      </div>
    </template>
    <p v-if="workspaceError" class="workspace-error" role="alert">{{ workspaceError }}</p>
    <div v-if="workspaceLoading && workspaceReady && !showWorkspaceSelection" class="workspace-switch-progress"
      role="status" aria-label="正在切换工作空间">
      <span aria-hidden="true"></span>
    </div>
    <AsyncViewState v-if="!workspaceReady && !showWorkspaceSelection && !workspaceError" class="workspace-startup" />
    <WorkspacesView
      v-else-if="showWorkspaceSelection || !workspaceReady"
      :workspaces="workspaceItems"
      :loading="workspaceLoading || workspaceSaving"
      :default-workspace-id="workspacePreference.defaultWorkspaceId || ''"
      :notice="workspaceNotice"
      @switch-workspace="switchWorkspace"
      @default-workspace="useDefaultWorkspace"
      @reload-workspaces="loadWorkspaces()"
    />
    <KeepAlive>
      <component
        v-if="workspaceReady && !showWorkspaceSelection"
        :key="workspaceComponentKey"
        ref="activeViewComponent"
        :is="activeComponent"
        v-bind="activeComponentProps"
        @switch-workspace="switchWorkspace"
        @default-workspace="useDefaultWorkspace"
        @reload-workspaces="loadWorkspaces()"
        @conversation-active="handleConversationActive"
        @history-saved="handleHistorySaved"
        @ask-ai="handleAskAiFromSearch"
        @update:panel="businessPanel = $event"
        @navigate="handleNavigate"
        @select-agent="handleSelectAgentShortcut"
        @open-favorite="handleOpenFavoriteShortcut"
      />
    </KeepAlive>

    <button
      v-if="
        !['workspaces', 'toolPublications', 'toolCategories'].includes(activeView) &&
        canAccessView(chatView)
      "
      :key="chatView"
      class="floating-new-conversation"
      :class="{ 'business-floating-new-chat': chatView === 'businessHome' }"
      v-floating-drag="chatView === 'businessHome' ? { storageKey: 'chatchat.business.floatingNewChat' } : undefined"
      type="button"
      title="新建对话"
      aria-label="新建对话"
      @click="handleNewConversation"
    >
      <Plus :size="16" stroke-width="2.2" aria-hidden="true" />
      <span>新建对话</span>
    </button>

    <template #right-panel="{ collapsed, toggleCollapsed }">
      <RightPanel
        v-if="workspaceReady && currentWorkspace?.layoutType === 'assistant' && chatView !== 'businessHome'"
        :collapsed="collapsed"
        :tenant-id="tenantId"
        :user-id="userId"
        @ask-ai="handleAskAiFromSearch"
        @navigate="handleNavigate"
        @open-document="handleOpenDocumentShortcut"
        @open-favorite="handleOpenFavoriteShortcut"
        @select-agent="handleSelectAgentShortcut"
        @toggle-collapsed="toggleCollapsed"
      />
    </template>
  </AssistantLayout>
</template>

<script src="./js/App.js"></script>

<style scoped src="./styles/app-workspace.css"></style>
