<template>
  <section class="native-markdown-report python-visual-report" aria-label="Markdown 图文报告">
    <button type="button" :disabled="downloading" @click="download">{{ downloading ? '正在打包…' : '下载图文报告 ZIP' }}</button>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="report.status === 'PARTIAL'" role="status">报告已部分交付，请查看正文中的图表缺失说明。</p>
    <component :is="MarkdownBody" />
  </section>
</template>

<script src="../js/components/NativeMarkdownReport.js"></script>
<style scoped src="../styles/components/native-markdown-report.css"></style>
