<template>
  <section ref="viewer" class="html-report-viewer" aria-label="交互式分析报告">
    <header v-if="document || report.entryFileId" aria-label="报告操作">
      <label v-if="versions?.length > 1" class="report-versions">报告版本
        <select :value="report.entryFileId" :title="report.entryPath" @change="$emit('select-version', $event.target.value)">
          <option v-for="(version, index) in versions" :key="version.entryFileId" :value="version.entryFileId">
            {{ index === 0 ? '最新 · ' : '' }}版本 {{ versions.length - index }} · {{ version.entryPath.replace(/^output\//, '') }}
          </option>
        </select>
      </label>
      <button v-if="document" type="button" @click="fullscreen">全屏查看</button>
      <button v-if="report.entryFileId" type="button" :disabled="loadingSource" :aria-expanded="source !== null" @click="toggleSource">
        {{ source === null ? '查看报告原文' : '收起报告原文' }}
      </button>
    </header>
    <p v-if="loading" role="status">正在加载分析报告…</p>
    <template v-else-if="error">
      <p v-if="error === '报告依赖文件缺失'" role="status">归档缺少报告依赖文件，无法交互预览。可查看报告原文。</p>
      <p v-else role="status">部分交互或预览功能暂不可用，可查看报告原文。</p>
      <slot name="fallback" />
    </template>
    <iframe v-if="document" ref="frame" :srcdoc="frameDocument" :style="{height: frameHeight + 'px'}" title="交互式分析报告" sandbox="allow-scripts" referrerpolicy="no-referrer" credentialless allow="camera 'none'; microphone 'none'; geolocation 'none'; clipboard-read 'none'; clipboard-write 'none'" />
    <p v-if="sourceError" role="status">{{ sourceError }}</p>
    <pre v-if="source !== null" class="html-report-source">{{ source }}</pre>
  </section>
</template>
<script src="../js/components/HtmlReportFrame.js"></script>
<style scoped src="../styles/components/html-report-frame.css"></style>
