<template>
  <section class="asset-data-preview" aria-label="分段数据预览" :aria-busy="busy">
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-else-if="result">
      <ExplorationDataTable v-if="result.table?.rows.length" :table="result.table" :paginate="false" />
      <pre v-else-if="result.segments?.length">{{ result.segments.join("\n\n") }}</pre>
      <p v-else>当前页没有可显示的内容。</p>
    </template>
    <p v-else-if="busy" role="status">正在读取预览…</p>
    <div class="asset-data-preview-controls">
      <button type="button" class="ghost-button" :disabled="busy || page === 0" @click="previous">上一页</button>
      <span>第 {{ page + 1 }} 页</span>
      <button type="button" class="ghost-button" :disabled="busy || result?.nextCursor == null" @click="next">下一页</button>
      <button v-if="error" type="button" class="ghost-button" :disabled="busy" @click="load(page)">重试</button>
    </div>
  </section>
</template>

<script src="../js/components/AssetDataPreview.js"></script>
