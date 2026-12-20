<template>
  <details class="report-files" open>
    <summary><Paperclip :size="16"/>文件 <span>{{ files.length }}</span><ChevronDown :size="16"/></summary>
    <ul>
      <li v-for="file in files" :key="file.id" :class="{current: selected ? selected.id === file.id : activeId === file.id}">
        <button type="button" class="file-open" :title="file.fileName" @click="browse(file)">
          <component :is="icon(file)" :size="18" :class="extension(file)" />
          <span>{{ file.fileName }}</span><small>{{ size(file.size) }}</small>
        </button>
        <button type="button" class="file-download" :disabled="!allowed" :aria-label="'下载 ' + file.fileName"
          :title="allowed ? '下载' : '当前角色没有报告导出权限'" @click="allowed && $emit('download', file)">
          <Download :size="16"/>
        </button>
      </li>
    </ul>
    <section v-if="selected" class="file-preview">
      <header><strong>{{ selected.fileName }}</strong><button type="button" aria-label="关闭预览" @click="close"><X :size="16"/></button></header>
      <p v-if="notice" role="status">{{ notice }}</p>
      <img v-else-if="url" :src="url" :alt="selected.fileName" />
      <template v-else-if="sheet">
        <small>{{ sheet.sheet }} · 首张工作表{{ sheet.partial ? '（最多显示 50 行、20 列，长文本已限制）' : '' }}</small>
        <div class="sheet"><table><tbody><tr v-for="(row,i) in sheet.rows" :key="i">
          <td v-for="(cell,j) in row" :key="j">{{ cell }}</td>
        </tr></tbody></table></div>
      </template>
      <pre v-else>{{ text }}</pre>
    </section>
  </details>
</template>
<script src="../js/components/ReportFiles.js"></script>
<style scoped src="../styles/components/report-files.css"></style>
