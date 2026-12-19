<template>
  <el-dialog v-model="visible" :title="'模板授权 · '+(view?.name || '数据库资产')" width="min(980px,95vw)"
    append-to-body destroy-on-close :close-on-click-modal="false" :before-close="close">
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <div v-loading="busy">
      <el-tabs v-model="tab" @tab-change="switchTab">
        <el-tab-pane label="模板授权" name="items">
          <template v-if="view">
            <el-alert :type="view.unrestricted?'warning':'info'" :closable="false" :title="notice" />
            <div class="grant-tools">
              <el-input v-model="search" placeholder="搜索模板名称或编码" clearable />
              <el-select v-model="filter" aria-label="授权状态">
                <el-option label="全部模板" value="all" />
                <el-option :label="'已授权（'+granted+'）'" value="yes" />
                <el-option label="未授权" value="no" />
              </el-select>
              <el-button @click="reload">刷新</el-button>
            </div>
            <el-table ref="grid" :key="generation" :data="pageRows" row-key="code" max-height="400"
              @selection-change="selected=$event" empty-text="没有匹配的 SQL 模板">
              <el-table-column type="selection" reserve-selection :selectable="r=>r.grantable || r.granted" width="44" />
              <el-table-column label="模板名称" min-width="245">
                <template #default="{row}"><strong>{{ row.title }}</strong><div class="grant-code">{{ row.code }}</div></template>
              </el-table-column>
              <el-table-column prop="source" label="来源" width="132" />
              <el-table-column prop="status" label="发布状态" width="146" />
              <el-table-column label="资产授权" width="110">
                <template #default="{row}"><el-tag :type="row.granted?'success':'info'">{{ row.granted?'已授权':view.unrestricted?'未设置':'未授权' }}</el-tag></template>
              </el-table-column>
            </el-table>
            <el-pagination v-model:current-page="page" layout="total, prev, pager, next" :page-size="10" :total="filtered.length" />
            <div class="grant-tools">
              <span>已勾选 {{ selected.length }} 项</span>
              <el-button link :disabled="!selected.length" @click="$refs.grid.clearSelection()">清空选择</el-button>
              <el-button type="danger" plain :disabled="!revokes.length || busy" @click="apply(false)">批量撤销（{{ revokes.length }}）</el-button>
              <el-button type="primary" :disabled="!adds.length || busy" @click="apply(true)">批量授权（{{ adds.length }}）</el-button>
            </div>
          </template>
        </el-tab-pane>
        <el-tab-pane label="授权变更记录" name="audit">
          <el-table :data="logs" max-height="440" empty-text="暂无授权变更记录">
            <el-table-column label="时间" width="195"><template #default="{row}">{{ new Date(row.time).toLocaleString() }}</template></el-table-column>
            <el-table-column prop="actor" label="操作人" width="115" />
            <el-table-column label="操作" width="142"><template #default="{row}">{{ row.activated?'启用白名单并授权':row.added.length?'授权':'撤销' }}</template></el-table-column>
            <el-table-column label="模板编码" min-width="235"><template #default="{row}">{{ [...row.added,...row.removed].join('、') }}</template></el-table-column>
          </el-table>
          <el-button :disabled="logPage===1" @click="history(logPage-1)">上一页</el-button>
          <el-button :disabled="logs.length!==20" @click="history(logPage+1)">下一页</el-button>
        </el-tab-pane>
      </el-tabs>
    </div>
  </el-dialog>
</template>
<script src="../scripts/components/TemplateGrants.js"></script>
<style scoped src="../styles/template-grants.css"></style>
