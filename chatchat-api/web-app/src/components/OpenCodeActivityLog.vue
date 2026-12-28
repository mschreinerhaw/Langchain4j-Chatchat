<template>
  <button v-if="rows.length && (completed || rows.length > 8)" type="button" class="activity-toggle"
    :aria-expanded="expanded" @click="expanded = !expanded">
    {{ expanded ? '收起' : '展开' }}执行记录（{{ rows.length }}）
  </button>
  <div v-if="rows.length && (!completed || expanded)" :class="{'activity-expanded': expanded}" ref="log" class="chat-analysis-live" role="log"
    aria-label="Agent执行动态" aria-live="polite" aria-relevant="additions text">
    <ol>
      <li v-for="activity in latestRows" :key="activity.id">
        <span>{{ agentDisplayLabel(activity.label) }}</span><span v-if="activity.text" class="chat-analysis-live-text">{{ agentDisplayLabel(activity.text) }}</span>
        <div v-if="activity.sql" class="live-query">
          <span>{{ activity.text === 'execute' ? 'Code Mode SQL · 脱敏预览' : 'SQL · 脱敏预览' }}</span>
          <pre>{{ activity.sql }}</pre>
        </div>
        <pre v-if="activity.output" class="chat-analysis-shell-output">{{ activity.output }}</pre>
        <span v-if="activity.outputTruncated">仅显示部分输出</span>
      </li>
    </ol>
  </div>
</template>
<script src="../js/components/OpenCodeActivityLog.js"></script>
<style scoped src="../styles/components/opencode-activity-log.css"></style>
