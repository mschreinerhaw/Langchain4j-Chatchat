<template>
  <section class="permission-console permission-audit-page">
    <header class="permission-page-heading">
      <div>
        <nav aria-label="面包屑">权限管理 <span>/</span> 报告水印</nav>
        <h1>报告水印</h1>
        <p>管理 PDF 水印、报告导出和成果文件下载权限。水印仅用于 PDF。</p>
      </div>
    </header>
    <nav class="permission-category-tabs" aria-label="报告导出管理">
      <button type="button" :class="{ active: tab === 'settings' }" @click="select('settings')">导出设置</button>
      <button type="button" :class="{ active: tab === 'audit' }" @click="select('audit')">导出审计</button>
    </nav>
    <p v-if="error" class="permission-notice error" role="alert">{{ error }}</p>
    <p v-if="success" class="permission-notice" role="status">{{ success }}</p>
    <form v-if="tab === 'settings' && policy" @submit.prevent="save">
      <div class="permission-toolbar">
        <label><span><input v-model="policy.watermarkEnabled" type="checkbox" /> 启用 PDF 水印</span></label>
        <label class="permission-search">水印文字
          <input v-model.trim="policy.watermark" :disabled="!policy.watermarkEnabled"
            :required="policy.watermarkEnabled" maxlength="120" placeholder="输入每页显示的水印" />
        </label>
        <button type="submit" class="permission-primary" :disabled="busy">保存设置</button>
      </div>
      <h2>允许导出的角色</h2>
      <p v-if="policy.version === 0">请明确授权可导出报告的角色。保存授权后，对应角色可导出。</p>
      <div class="permission-toolbar">
        <label class="permission-search">角色名称
          <input v-model="roleQuery" type="search" placeholder="搜索角色名称" @keydown.enter.prevent />
        </label>
      </div>
      <div class="permission-table-wrap">
        <table class="permission-table">
          <thead><tr><th>角色</th><th>允许导出 PDF 和下载成果文件</th></tr></thead>
          <tbody>
            <tr v-for="role in visibleRoles" :key="role.id">
              <td>{{ role.name }} <span v-if="!role.enabled">（已停用）</span></td>
              <td>
                <input v-model="policy.roleIds" type="checkbox" :value="role.id" :disabled="!role.enabled"
                  :aria-label="`允许 ${role.name} 导出 PDF 和下载成果文件`" />
              </td>
            </tr>
            <tr v-if="!filteredRoles.length">
              <td colspan="2" class="permission-empty">{{ roles.length ? "未找到匹配的角色" : "当前租户暂无角色" }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <footer class="permission-pagination" aria-label="角色列表分页">
        <span>共 {{ filteredRoles.length }} 个角色，已选 {{ policy.roleIds.length }} 个</span>
        <button type="button" :disabled="rolePage <= 1" @click="rolePage--">上一页</button>
        <span>{{ rolePage }} / {{ rolePageCount }}</span>
        <button type="button" :disabled="rolePage >= rolePageCount" @click="rolePage++">下一页</button>
      </footer>
    </form>
    <section v-else-if="tab === 'audit'" class="export-log" aria-label="导出审计日志" :aria-busy="busy">
      <header>
        <h2>审计记录</h2><span>共 {{ audit.total }} 条</span>
        <button type="button" :disabled="busy" @click="loadAudit(page)">
          <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M20 11a8 8 0 1 0-2 6M20 4v7h-7"/></svg>
          {{ busy ? '加载中…' : '刷新' }}
        </button>
      </header>
      <div class="log-scroll" role="region" aria-label="审计记录列表" tabindex="0">
        <table>
          <colgroup><col style="width:182px"><col style="width:16%"><col style="width:132px"><col style="width:106px"><col style="width:25%"><col></colgroup>
          <thead><tr><th>操作时间</th><th>操作人</th><th>操作类型</th><th>结果</th><th>操作对象</th><th>详情</th></tr></thead>
          <tbody>
            <tr v-for="row in audit.items" :key="row.id">
              <td class="log-time">{{ formatTime(row.createdAt) }}</td>
              <td>{{ row.actorName || row.actorId || '—' }}</td>
              <td>{{ actions[row.actionName] || row.actionName || '—' }}</td>
              <td><span class="log-result" :data-result="row.result">{{ results[row.result] || row.result || '—' }}</span></td>
              <td>
                <span v-if="row.resourceId === 'settings'">报告导出设置</span>
                <details v-else-if="row.resourceId">
                  <summary :title="row.resourceId"><span>{{ shortId(row.resourceId) }}</span></summary>
                  <div class="log-id">{{ row.resourceId }}</div>
                  <button type="button" @click="copyId(row)">{{ copied.id === row.id ? copied.message : '复制完整标识' }}</button>
                </details>
                <span v-else>—</span>
              </td>
              <td class="log-detail">{{ formatDetail(row.detail) }}</td>
            </tr>
            <tr v-if="!audit.items.length"><td colspan="6" class="permission-empty">{{ busy ? '正在加载审计记录…' : error ? '审计记录加载失败，请刷新重试' : '暂无审计记录' }}</td></tr>
          </tbody>
        </table>
      </div>
      <footer class="permission-pagination">
        <span>第 {{ page }} 页，共 {{ Math.max(1, audit.pages) }} 页</span>
        <button type="button" :disabled="busy || page <= 1" @click="loadAudit(page - 1)">上一页</button>
        <button type="button" :disabled="busy || page >= audit.pages" @click="loadAudit(page + 1)">下一页</button>
      </footer>
    </section>
    <p v-else-if="busy" role="status">正在加载设置…</p>
  </section>
</template>

<script src="../js/views/ReportWatermarkView.js"></script>

<style scoped>
.export-log {
  min-width: 0;
  max-width: 100%;
  background: #fff;
  border: 1px solid #dfe6f0;
  border-radius: 12px;
  overflow: hidden;
  color: #263750;
  box-shadow: 0 2px 6px #20396906;
}
.export-log header { display:flex; align-items:center; gap:10px; padding:16px 20px; color:#64748b; font-size:13px }
.export-log h2 { margin:0; color:#172942; font-size:16px }
.export-log header button { display:flex; align-items:center; gap:6px; margin-left:auto }
.log-scroll { overflow:auto; max-height: min(64vh, 760px); }
.export-log table { width:100%; min-width:940px; table-layout:fixed; border-spacing:0; text-align:left; font-size:13px }
.export-log th, .export-log td { padding:14px 16px; border-bottom:1px solid #ebeff5; vertical-align:middle; line-height:20px; overflow-wrap:anywhere; white-space:normal }
.export-log th { position:sticky; top:0; z-index:1; background:#f4f7fc; color:#52647c; font-weight:600; text-align:left }
.export-log tr:hover td { background:#f8fbff }
.export-log .log-time { white-space:nowrap; font-variant-numeric:tabular-nums }
.log-detail, .log-time { color:#52647c }
.log-result { display:inline-flex; align-items:center; gap:6px; font-size:12px; padding:2px 9px; border-radius:14px; background:#eef2f7 }
.log-result::before { content:""; width:6px; height:6px; border-radius:50%; background:currentColor }
.log-result[data-result=success] { color:#047454; background:#e6f8ef }
.log-result[data-result=authorized] { color:#2157b4; background:#eaf2ff }
.log-result[data-result=denied] { color:#995000; background:#fff3df }
.log-result[data-result=failure] { color:#b52c32; background:#ffeded }
.export-log summary { cursor:pointer; color:#2459af; font:13px/20px ui-monospace,monospace }
.log-id { user-select:all; margin:8px 0; padding:8px; background:#eef3fa; font:12px/1.6 ui-monospace,monospace; border-radius:6px }
.export-log details button { padding:4px 8px; font-size:12px }
.export-log .permission-pagination { margin:0; padding:12px 18px; flex-wrap:wrap; border:0 }
</style>
