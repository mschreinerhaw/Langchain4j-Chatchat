<template>
  <section class="analysis-live-preview" aria-label="分析成果预览">
    <p>分析成果预览</p>
    <div class="message-markdown" v-html="renderMarkdown(content)"></div>
  </section>
</template>
<script src="../js/components/LiveAnalysisPreview.js"></script>
<style scoped src="../styles/components/live-analysis-preview.css"></style>
