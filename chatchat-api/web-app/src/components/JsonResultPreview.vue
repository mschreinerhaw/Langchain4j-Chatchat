<template>
  <section class="json-result" aria-label="分析数据">
    <JsonResultNode v-if="document.node" :node="document.node" expanded />
    <p v-else role="status">暂时无法显示分析数据。</p>
  </section>
</template>

<script src="../js/components/JsonResultPreview.js"></script>
<style scoped src="../styles/components/json-result-preview.css"></style>
