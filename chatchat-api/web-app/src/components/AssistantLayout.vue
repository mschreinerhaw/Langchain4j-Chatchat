<template>
  <div
    class="assistant-app"
    :class="{
      'sidebar-collapsed': sidebarCollapsed,
      'workspace-studio': layoutType === 'studio',
      'workspace-management': layoutType === 'management',
      'assistant-right-collapsed': rightPanelCollapsed,
      'portal-frame-no-sidebar': embedLayout?.hideSidebar,
      'portal-frame-no-navigation': embedLayout?.hideNavigation,
      'portal-frame-no-logout': embedLayout?.hideLogout,
    }"
  >
    <AssistantSidebar
      v-if="!embedLayout?.hideSidebar"
      :active-view="activeView"
      :active-conversation-id="activeConversationId"
      :collapsed="sidebarCollapsed"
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
      :nav-items="navItems"
      :recent-conversations="recentConversations"
      :user-id="userId"
      :open-page-account="openPageAccount"
      :show-conversation-history="layoutType === 'assistant'"
      @delete-conversation="$emit('delete-conversation', $event)"
      @delete-conversations="$emit('delete-conversations', $event)"
      @favorite-conversation="$emit('favorite-conversation', $event)"
      @navigate="$emit('navigate', $event)"
      @refresh-history="$emit('refresh-history')"
      @load-more-history="$emit('load-more-history')"
      @load-history-manager="$emit('load-history-manager', $event)"
      @rename-conversation="$emit('rename-conversation', $event)"
      @select-conversation="$emit('select-conversation', $event)"
      @toggle-sidebar="sidebarCollapsed = !sidebarCollapsed"
      @logout="$emit('logout')"
    >
      <template #workspace-switcher><slot name="workspace-switcher" /></template>
      <template v-if="$slots['workspace-navigation']" #workspace-navigation="scope">
        <slot name="workspace-navigation" v-bind="scope" />
      </template>
    </AssistantSidebar>

    <main class="assistant-main">
      <button v-if="embedLayout?.hideSidebar && !embedLayout.hideLogout" type="button" @click="$emit('logout')">退出登录</button>
      <section class="assistant-content">
        <slot />
      </section>

      <aside v-if="layoutType === 'assistant'" class="assistant-right">
        <slot
          name="right-panel"
          :collapsed="rightPanelCollapsed"
          :toggle-collapsed="toggleRightPanel"
        />
      </aside>
    </main>
  </div>
</template>

<script src="../js/components/AssistantLayout.js"></script>
