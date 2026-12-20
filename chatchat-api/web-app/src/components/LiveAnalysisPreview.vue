<template>
  <section class="analysis-live-preview" :aria-label="label">
    <p>{{ label }}</p>
    <div class="message-markdown" v-html="renderMarkdown(content)"></div>
  </section>
</template>
<script src="../js/components/LiveAnalysisPreview.js"></script>
<style scoped src="../styles/components/live-analysis-preview.css"></style>
