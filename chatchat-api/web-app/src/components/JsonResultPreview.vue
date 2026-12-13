<template>
  <section class="json-result" :aria-label="name">
    <JsonResultNode v-if="document.node" :node="document.node" expanded />
    <p v-else role="status">{{ document.message }}</p>
    <details v-if="document.node">
      <summary>查看 JSON 原文</summary>
      <pre class="chat-json-preview">{{ source }}</pre>
    </details>
    <pre v-else class="chat-json-preview">{{ source }}</pre>
  </section>
</template>

<script src="../js/components/JsonResultPreview.js"></script>
<style scoped src="../styles/components/json-result-preview.css"></style>
