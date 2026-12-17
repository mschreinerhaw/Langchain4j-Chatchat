<template>
  <section v-if="evidence?.candidates?.length" class="sql-metadata-evidence" aria-label="元数据证据">
    <strong>候选表与结构证据</strong>
    <div v-for="table in evidence.candidates" :key="table.tableRef" class="sql-metadata-candidate">
      <button type="button" @click="inspect(table)" :disabled="loading">{{ [table.database,table.schema,table.tableName].filter(Boolean).join('.') }}</button>
      <p>{{ table.reason }}</p><small>字段预览：{{ table.keyColumns.slice(0,8).join('、') }}{{ table.keyColumns.length>8?'…':'' }}</small>
      <button type="button" :disabled="locked || loading" @click="$emit('reference',table)">引用到工程 SQL</button>
      <small v-if="table.relationsStatus === 'NOT_COLLECTED'">尚无已采集的外键关系证据</small>
    </div>
    <p v-if="loading" role="status">正在读取当前授权字段…</p><p v-if="error" role="alert">{{ error }}</p>
    <details v-if="detail" open><summary>{{ detail.tableName }} · {{ detail.columns.length }} 个可见字段</summary>
      <input type="search" v-model="filter" placeholder="搜索字段、类型或注释" aria-label="筛选可见字段" />
      <div class="sql-metadata-table-scroll"><table><thead><tr><th>字段</th><th>类型</th><th>键</th><th>注释</th></tr></thead>
        <tbody><tr v-for="column in visibleColumns()" :key="column.name"><td>{{ column.name }}</td><td>{{ column.columnType || column.dataType }}</td><td>{{ column.columnKey || '未提供' }}</td><td>{{ column.comment || '未提供' }}</td></tr></tbody></table></div>
      <strong>本表引用的外键</strong>
      <p v-if="detail.relationsStatus === 'NOT_COLLECTED'">此快照尚未采集外键证据。</p>
      <ul v-else-if="detail.foreignKeys?.some(key=>key.source==='JDBC_IMPORTED_KEYS')"><li v-for="(key, index) in detail.foreignKeys.filter(key=>key.source==='JDBC_IMPORTED_KEYS')" :key="index">{{ key.column }} → {{ [key.referencedDatabase,key.referencedSchema,key.referencedTable,key.referencedColumn].filter(Boolean).join('.') }}（JDBC 外键元数据）</li></ul>
      <p v-else>当前授权范围没有可展示的已采集外键。</p>
      <button type="button" :disabled="loading" @click="incoming()">查看哪些表引用了本表</button>
      <div v-if="references">
        <ul v-if="references.pairs.length"><li v-for="(pair,i) in references.pairs" :key="i">{{ pair }}</li></ul>
        <p v-else>当前页没有可见的已采集引用。</p>
        <button v-if="references.page>1" type="button" @click="incoming(references.page-1)">上一页</button>
        <button v-if="references.more" type="button" @click="incoming(references.page+1)">下一页</button>
      </div>
      <small>已采集外键只证明物理约束；业务关联与统计口径仍需明确依据。</small>
    </details>
  </section>
</template>
<script src="../../js/components/sql-studio/SqlMetadataEvidence.js"></script>
