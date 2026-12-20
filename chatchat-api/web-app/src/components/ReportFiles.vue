<template>
  <div class="report-files">
    <button type="button" class="files-trigger" aria-haspopup="dialog" :title="'查看会话文件（' + files.length + '）'"
      :aria-label="'查看会话文件，共 ' + files.length + ' 个文件'" @click="drawer.showModal()">
      <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
        <circle cx="5.5" cy="6.5" r="3"/><circle cx="5.5" cy="17.5" r="3"/>
        <path d="M12 6.5h9.5M12 17.5h6"/>
      </svg>
    </button>
    <dialog ref="drawer" class="files-drawer" aria-label="会话文件" @click.self="drawer.close()">
      <div class="drawer-body">
        <header><Paperclip :size="18"/><strong>文件</strong><span>{{ files.length }}</span>
          <button type="button" aria-label="关闭文件列表" @click="drawer.close()"><X :size="18"/></button>
        </header>
        <ul>
          <li v-for="file in files" :key="file.id" :class="{current: selected?.id === file.id}">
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
      </div>
    </dialog>
    <dialog ref="preview" class="file-preview" :aria-label="selected?.fileName" @cancel.prevent="close" @click.self="close">
      <div v-if="selected" class="preview-body">
        <header><component :is="icon(selected)" :size="18"/><strong :title="selected.fileName">{{ selected.fileName }}</strong>
          <button type="button" class="file-download" :disabled="!allowed"
            :title="allowed ? '下载' : '当前角色没有报告导出权限'" @click="allowed && $emit('download',selected)">
            <Download :size="16"/>下载
          </button>
          <button type="button" aria-label="关闭预览" @click="close"><X :size="18"/></button>
        </header>
        <div class="preview-content">
          <HtmlReportFrame v-if="selected.report" :report="selected.report" />
          <p v-else-if="notice" role="status">{{ notice }}</p>
          <img v-else-if="url" :src="url" :alt="selected.fileName" />
          <template v-else-if="sheet">
            <small>{{ sheet.sheet }} · 首张工作表{{ sheet.partial ? '（最多显示 50 行、20 列，长文本已限制）' : '' }}</small>
            <div class="sheet"><table><tbody><tr v-for="(row,i) in sheet.rows" :key="i">
              <td v-for="(cell,j) in row" :key="j">{{ cell }}</td>
            </tr></tbody></table></div>
          </template>
          <pre v-else>{{ text }}</pre>
        </div>
      </div>
    </dialog>
  </div>
</template>
<script src="../js/components/ReportFiles.js"></script>
<style scoped src="../styles/components/report-files.css"></style>
