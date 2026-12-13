<template>
  <div v-if="rows.length" ref="log" class="chat-analysis-live" role="log"
    aria-label="Agent执行动态" aria-live="polite" aria-relevant="additions text">
    <ol>
      <li v-for="activity in latestRows" :key="activity.id">
        <span>{{ agentDisplayLabel(activity.label) }}</span><span v-if="activity.text" class="chat-analysis-live-text">{{ agentDisplayLabel(activity.text) }}</span>
        <pre v-if="activity.output" class="chat-analysis-shell-output">{{ activity.output }}</pre>
        <span v-if="activity.outputTruncated">仅显示部分输出</span>
      </li>
    </ol>
  </div>
</template>
<script src="../js/components/OpenCodeActivityLog.js"></script>
<style scoped src="../styles/components/opencode-activity-log.css"></style>
