<template>
  <div v-if="rows.length" ref="log" class="chat-analysis-live" role="log"
    aria-label="OpenCode 执行动态" aria-live="polite" aria-relevant="additions text" tabindex="0" @scroll="recordScroll">
    <ol>
      <li v-for="activity in rows" :key="activity.id">
        <span>{{ activity.label }}</span><span v-if="activity.text" class="chat-analysis-live-text">{{ activity.text }}</span>
      </li>
    </ol>
  </div>
</template>
<script src="../js/components/OpenCodeActivityLog.js"></script>
<style scoped src="../styles/components/opencode-activity-log.css"></style>
