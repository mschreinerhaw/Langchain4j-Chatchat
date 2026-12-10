<template>
  <HtmlReportFrame v-if="report?.htmlReport" :report="report.htmlReport">
    <template #fallback>
      <NativeMarkdownReport v-if="report.markdownReport" :report="report" />
      <ReportRenderer v-else :report="report" :fallback-markdown="fallbackMarkdown" />
    </template>
  </HtmlReportFrame>
  <NativeMarkdownReport v-else-if="report?.markdownReport" :report="report" />
  <ReportRenderer v-else :report="report" :fallback-markdown="fallbackMarkdown" />
</template>
<script src="../js/components/LegacyPythonVisualReport.js"></script>
