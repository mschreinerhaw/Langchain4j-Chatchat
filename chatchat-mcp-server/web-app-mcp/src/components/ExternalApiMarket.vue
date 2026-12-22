<template>
  <section v-loading="busy" class="workspace-panel external-market">
    <header class="panel-heading">
      <div v-if="importing">
        <h2>API 批量导入</h2>
        <p>从数据库、SQL 文件或 Excel 导入接口定义，再到 API 市场同步并注册。</p>
      </div>
      <div v-else>
        <h2>API 市场</h2>
        <p>同步当前来源的接口定义。注册状态仅反映本来源的绑定，历史模板可在模板目录查看。</p>
      </div>
      <div v-if="importing">
        <el-button @click="download(true)">下载 Excel 模板</el-button>
        <el-button v-if="current" @click="$emit('market')">前往 API 市场</el-button>
        <el-button type="primary" @click="openSource()">新增来源</el-button>
      </div>
      <div v-else>
        <el-button :disabled="!current" @click="sync">同步</el-button>
        <el-button type="primary" :disabled="!picks.length" @click="inspect(picks[0],picks.slice(1))">
          注册选中{{ picks.length ? '（'+picks.length+'）' : '' }}
        </el-button>
      </div>
    </header>
    <el-empty v-if="!sources.length" description="尚未配置 API 来源">
      <el-button v-if="!importing" @click="$emit('import')">前往 API 批量导入</el-button>
    </el-empty>
    <template v-else>
      <div class="market-toolbar">
        <el-select v-model="selected" filterable placeholder="选择来源" @change="selectSource">
          <el-option v-for="s in sources" :key="s.id" :value="s.id"
            :label="sourceLabel(s)" />
        </el-select>
        <template v-if="importing">
          <el-popconfirm title="移除来源、待同步数据和未注册的候选项？" @confirm="removeSource">
            <template #reference><el-button type="danger" plain>移除来源</el-button></template>
          </el-popconfirm>
          <el-button v-if="manual" @click="openSource(true)">继续导入</el-button>
          <el-button :disabled="!manual && !current?.lastAttempt" @click="download(false)">导出 Excel</el-button>
          <template v-if="!manual">
            <span>每隔</span><el-input-number v-model="minutes" :min="0" :max="10080" :precision="0" />
            <span>分钟，0 为暂停</span><el-button @click="schedule">保存周期</el-button>
          </template>
        </template>
        <template v-else>
          <el-input v-model.trim="query" clearable placeholder="搜索中文简称或英文名称" @keyup.enter="search" @clear="search" />
          <el-select v-model="status" class="market-status" clearable placeholder="全部状态" @change="search">
            <el-option label="已注册" value="registered" />
            <el-option label="可注册" value="available" />
            <el-option label="不可注册" value="blocked" />
            <el-option label="定义已变更" value="changed" />
          </el-select>
          <el-button @click="search">查询</el-button>
        </template>
      </div>
      <el-alert :closable="false" :type="current?.result==='FAILED'?'error':'info'" :title="summary" />
      <details v-if="importing && current?.config.format==='SQL'" class="market-saved-query">
        <summary>查看 SQL 查询语句</summary>
        <pre>{{ current.config.querySql }}</pre>
      </details>
      <el-alert v-if="importing && receipt" :title="receipt" type="success" :closable="false" />
      <template v-if="!importing">
        <el-table :data="items" stripe border empty-text="暂无匹配接口，请检查来源或点击同步" @selection-change="picks=$event">
          <el-table-column type="selection" width="46" :selectable="eligible" />
          <el-table-column prop="title" label="API" min-width="150" show-overflow-tooltip />
          <el-table-column prop="name" label="英文名称" min-width="175" show-overflow-tooltip />
          <el-table-column label="来源状态" min-width="136">
            <template #default="{row}">{{ row.status==='REVIEW'?'已发布':labels[row.status] }}</template>
          </el-table-column>
          <el-table-column label="注册状态" min-width="128">
            <template #default="{row}">
              <el-tag :type="row.changed?'warning':row.serviceId?'success':'info'">
                {{ row.changed?'定义已变更':row.serviceId?'已注册':eligible(row)?'可注册':'不可注册' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="version" label="版本" min-width="120" show-overflow-tooltip />
          <el-table-column width="175" label="操作">
            <template #default="{row}">
              <el-button link type="primary" :disabled="['INVALID','MISSING'].includes(row.status)" @click="inspect(row)">
                {{ eligible(row)?'审核注册':'查看定义' }}
              </el-button>
              <el-button v-if="row.serviceId" link type="primary" @click="$emit('test',row)">请求测试</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination :current-page="page" :page-size="30" :total="total" layout="total, prev, pager, next" @current-change="go" />
      </template>
    </template>
    <el-dialog v-model="creating" :title="existing?'继续导入':'新增 API 来源'" destroy-on-close width="min(680px,94vw)" append-to-body>
      <el-form label-position="top">
        <el-form-item label="来源名称"><el-input v-model.trim="form.name" :disabled="existing" maxlength="100" /></el-form-item>
        <el-form-item label="接入方式">
          <el-radio-group v-model="mode" :disabled="busy" @change="target='ld_dataservice_api';clearFile()">
            <el-radio-button v-if="!existing" value="DB">数据库同步</el-radio-button>
            <el-radio-button value="DDL">SQL 文件导入</el-radio-button>
            <el-radio-button value="EXCEL">Excel 导入导出</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <template v-if="mode!=='DB'">
          <el-form-item label="目标表" required>
            <el-select v-model="target" :disabled="busy" :filterable="mode==='DDL'" :allow-create="mode==='DDL'" @change="clearFile">
              <el-option label="接口定义 · ld_dataservice_api" value="ld_dataservice_api" />
              <el-option v-if="mode==='DDL'" label="通用接口定义 · external_api" value="external_api" />
            </el-select>
          </el-form-item>
          <div class="import-instructions">
            <span v-if="mode==='DDL'">请选择包含 INSERT INTO … VALUES 的 UTF-8 文件。仅解析接口定义，不执行 SQL。</span>
            <template v-else>
              <span>在模板的 API 工作表填写数据，保留表头。</span>
              <el-button link type="primary" @click="download(true)">下载 Excel 模板</el-button>
            </template>
          </div>
          <div class="import-picker" :class="{ 'is-over': dragging, 'has-file': upload }"
            @dragover.prevent="dragging=true" @dragleave.prevent="dragging=false"
            @drop.prevent="chooseFile($event.dataTransfer.files)">
            <input ref="fileInput" type="file" hidden :accept="extension" :disabled="busy"
              @change="chooseFile($event.target.files)" />
            <el-button type="primary" plain :disabled="busy" @click="$refs.fileInput.click()">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M12 16V3m-5 5 5-5 5 5M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4" />
              </svg>
              {{ upload?'更换文件':'选择文件' }}
            </el-button>
            <div class="import-info" aria-live="polite">
              <strong>{{ upload ? upload.name : '或将文件拖到此处' }}</strong>
              <span>{{ upload ? fileSize : mode==='DDL' ? '.sql · 文件上限 5 MB' : '.xlsx · 文件上限 5 MB' }}</span>
            </div>
            <el-button v-if="upload" link type="danger" :disabled="busy" @click="clearFile">移除</el-button>
          </div>
          <p v-if="fileError" role="alert" class="import-error">{{ fileError }}</p>
        </template>
        <template v-else>
        <el-form-item label="查询方式">
          <el-radio-group v-model="form.format">
            <el-radio value="STANDARD">标准表</el-radio>
            <el-radio value="SQL">SQL 查询</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="元数据库资产">
          <el-select v-model="form.datasourceId" filterable><el-option v-for="a in databases" :key="a.id" :value="a.id" :label="a.name || a.id" /></el-select>
        </el-form-item>
        <ImportDatabase v-model="form.database" :asset-id="form.datasourceId" @error="$emit('error',$event)" />
        <template v-if="form.format==='SQL'">
          <el-form-item label="SQL 查询语句" required>
            <el-input v-model="form.querySql" type="textarea" class="market-query" :rows="8"
              maxlength="16000" show-word-limit spellcheck="false" resize="vertical"
              :placeholder="'SELECT id, api_id, api_name, description, state,\n       params, response_columns, version\nFROM api_definitions'"/>
          </el-form-item>
          <div class="market-query-help">
            仅支持一条只读 SELECT，可使用 JOIN、WHERE 和 ORDER BY。表名无需加库名。<br>
            必需列为 <code>id, api_id, api_name, description, state</code>，可用 AS 指定别名。<br>
            可选列为 <code>params, response_columns, version</code>。id 须唯一，state 为 0 表示已发布。
          </div>
        </template>
        <template v-else>
          <el-form-item label="表或视图名称"><el-input v-model.trim="form.tableName" placeholder="填写所选库内的表名或视图名" /></el-form-item>
          <p>读取 {{ liveTable ? 'dedup_row_id' : 'id' }}、api_id、api_name、description、params、response_columns、version、state。</p>
        </template>
        <el-form-item label="自动同步间隔（分钟，0 为仅手动）"><el-input-number v-model="form.intervalMinutes" :min="0" :max="10080" :precision="0" /></el-form-item>
        </template>
        <p v-if="mode!=='DB'">每个文件最多 10,000 条，超过请分文件导入同一来源。相同 id 更新，未提交的记录保留。导入后需在 API 市场同步。</p>
      </el-form>
      <template #footer><el-button @click="creating=false">取消</el-button><el-button type="primary" :loading="busy" :disabled="!ready" @click="create">{{ mode==='DB'?'保存来源':'确认导入' }}</el-button></template>
    </el-dialog>
    <el-dialog v-model="reviewing" title="审核外部定义" width="min(720px,94vw)" append-to-body>
      <template v-if="detail">
        <h3>{{ detail.title }} · {{ detail.name }}</h3>
        <p v-if="canRegister">注册后模板默认停用，测试通过后再启用和授权。</p>
        <p>{{ detail.description }}</p>
        <p>来源版本 {{ detail.version || '未提供' }}</p>
        <el-tabs><el-tab-pane label="请求参数"><pre>{{ JSON.stringify(detail.input,null,2) }}</pre></el-tab-pane>
          <el-tab-pane label="返回字段"><pre>{{ JSON.stringify(detail.output,null,2) }}</pre></el-tab-pane></el-tabs>
        <el-form v-if="canRegister" label-position="top">
          <el-form-item label="平台英文名称"><el-input v-model.trim="review.toolName" /></el-form-item>
          <el-form-item label="绑定已审核的接口网关">
            <el-select v-model="review.gatewayId" filterable @change="selectGateway">
              <el-option v-for="g in gateways" :key="g.id" :label="(g.name||g.toolName)+' · '+g.urlTemplate" :value="g.id" />
            </el-select>
          </el-form-item>
          <div v-if="review.gatewayId" class="row g-2">
            <div class="col-md-3"><el-form-item label="请求方法"><el-select v-model="review.method"><el-option label="GET" value="GET"/><el-option label="POST" value="POST"/></el-select></el-form-item></div>
            <div class="col-md-9"><el-form-item label="服务路径"><el-input v-model.trim="review.servicePath" placeholder="/service/your-api" /></el-form-item></div>
          </div>
          <el-form-item v-if="review.gatewayId && review.method === 'POST'" label="请求体模板">
            <el-input v-model="review.bodyTemplate" type="textarea" :rows="3" placeholder="JSON 请求体，可引用入参" />
          </el-form-item>
          <el-checkbox v-model="review.readOnlyVerified">已核对网关路由、只读语义、参数和下游行列权限</el-checkbox>
        </el-form>
      </template>
      <template #footer><el-button @click="reviewing=false">关闭</el-button>
        <el-button v-if="canRegister" type="primary" :loading="busy" :disabled="!review.readOnlyVerified || !review.gatewayId || !review.toolName || !review.servicePath" @click="register">{{ queue.length?'注册并审核下一项（剩余 '+queue.length+'）':'注册为停用模板' }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>
<script src="../scripts/components/ExternalApiMarket.js"></script>
<style scoped src="../styles/components/external-api-market.css"></style>
