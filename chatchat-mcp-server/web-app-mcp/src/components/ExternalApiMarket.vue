<template>
  <section v-loading="busy" class="workspace-panel external-market">
    <header class="panel-heading">
      <div><h2>外部 API 接入中心</h2>
        <p>同步来源定义后，逐项审核并绑定网关。新模板默认停用，测试和授权仍在平台完成。</p>
      </div>
      <el-button type="primary" @click="openSource">接入来源</el-button>
    </header>
    <el-empty v-if="!sources.length" description="可接入标准表、LiveData 表或已有业务视图" />
    <template v-else>
      <div class="market-toolbar">
        <el-select v-model="selected" placeholder="选择来源" @change="selectSource">
          <el-option v-for="s in sources" :key="s.id" :value="s.id" :label="s.config.name+' · '+s.config.tableName" />
        </el-select>
        <el-button @click="sync">立即同步</el-button>
        <el-popconfirm title="移除来源和未注册的候选项？已注册来源只能暂停。" @confirm="removeSource">
          <template #reference><el-button type="danger" plain>移除来源</el-button></template>
        </el-popconfirm>
        <span>每隔</span><el-input-number v-model="minutes" :min="0" :max="10080" :precision="0" />
        <span>分钟，0 为暂停</span><el-button @click="schedule">保存周期</el-button>
      </div>
      <el-alert :closable="false" :type="current?.result==='FAILED'?'error':'info'" :title="summary" />
      <div class="market-toolbar">
        <el-input v-model.trim="query" clearable placeholder="搜索中文简称或英文名称" @keyup.enter="search" @clear="search" />
        <el-button @click="search">查询</el-button>
      </div>
      <el-table :data="items" stripe empty-text="暂无匹配的接口">
        <el-table-column prop="title" label="中文简称" min-width="160" show-overflow-tooltip />
        <el-table-column prop="name" label="英文名称" min-width="170" show-overflow-tooltip />
        <el-table-column label="来源状态" min-width="130">
          <template #default="{row}">{{ labels[row.status] }}</template>
        </el-table-column>
        <el-table-column label="平台注册" min-width="140">
          <template #default="{row}">{{ row.changed?'定义已变更':row.serviceId?'已生成模板':'未注册' }}</template>
        </el-table-column>
        <el-table-column width="125" label="操作">
          <template #default="{row}"><el-button link type="primary" :disabled="['INVALID','MISSING'].includes(row.status)" @click="inspect(row)">查看定义</el-button></template>
        </el-table-column>
      </el-table>
      <el-pagination :current-page="page" :page-size="30" :total="total" layout="total, prev, pager, next" @current-change="go" />
    </template>
    <el-dialog v-model="creating" title="接入外部 API 来源" width="min(680px,94vw)" append-to-body>
      <el-form label-position="top">
        <el-form-item label="来源名称"><el-input v-model.trim="form.name" maxlength="100" /></el-form-item>
        <el-form-item label="元数据库资产">
          <el-select v-model="form.datasourceId" filterable><el-option v-for="a in databases" :key="a.id" :value="a.id" :label="a.name || a.id" /></el-select>
        </el-form-item>
        <el-form-item label="接入方式">
          <el-radio-group v-model="form.format" @change="preset">
            <el-radio-button value="STANDARD">标准表</el-radio-button>
            <el-radio-button value="LIVEDATA">LiveData 兼容</el-radio-button>
            <el-radio-button value="MAPPED">关联表或视图</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="表或视图名称"><el-input v-model.trim="form.tableName" placeholder="可使用 schema.table" /></el-form-item>
        <template v-if="form.format==='MAPPED'">
          <el-checkbox v-model="linked">关联另一张表</el-checkbox>
          <div v-if="linked" class="market-fields">
            <el-input v-model.trim="relation.tableName" placeholder="关联表名" />
            <el-input v-model.trim="relation.localColumn" placeholder="主表关联键" />
            <el-input v-model.trim="relation.remoteColumn" placeholder="关联表唯一键" />
          </div>
          <p>填写列名。关联字段使用 related.列名，复杂关联请先建立视图。</p>
          <div class="market-fields">
            <el-form-item v-for="(label,key) in fields" :key="key" :label="label">
              <el-input v-model.trim="columns[key]" />
            </el-form-item>
          </div>
        </template>
        <p v-else>读取 {{ form.format==='LIVEDATA'?'dedup_row_id':'id' }}、api_id、api_name、description、params、response_columns、version、state。</p>
        <el-form-item label="自动同步间隔（分钟，0 为仅手动）"><el-input-number v-model="form.intervalMinutes" :min="0" :max="10080" :precision="0" /></el-form-item>
      </el-form>
      <template #footer><el-button @click="creating=false">取消</el-button><el-button type="primary" :loading="busy" @click="create">保存并同步</el-button></template>
    </el-dialog>
    <el-dialog v-model="reviewing" title="审核外部定义" width="min(720px,94vw)" append-to-body>
      <template v-if="detail">
        <h3>{{ detail.title }} · {{ detail.name }}</h3>
        <p>{{ detail.description }}</p>
        <p>来源版本 {{ detail.version || '未提供' }}</p>
        <el-tabs><el-tab-pane label="请求参数"><pre>{{ JSON.stringify(detail.input,null,2) }}</pre></el-tab-pane>
          <el-tab-pane label="返回字段"><pre>{{ JSON.stringify(detail.output,null,2) }}</pre></el-tab-pane></el-tabs>
        <el-form v-if="canRegister" label-position="top">
          <el-form-item label="平台英文名称"><el-input v-model.trim="review.toolName" /></el-form-item>
          <el-form-item label="绑定已审核的接口网关">
            <el-select v-model="review.gatewayId" filterable>
              <el-option v-for="g in gateways" :key="g.id" :label="(g.name||g.toolName)+' · '+g.method" :value="g.id" />
            </el-select>
          </el-form-item>
          <el-checkbox v-model="review.readOnlyVerified">已核对网关路由、只读语义、参数和下游行列权限</el-checkbox>
        </el-form>
      </template>
      <template #footer><el-button @click="reviewing=false">关闭</el-button>
        <el-button v-if="canRegister" type="primary" :loading="busy" :disabled="!review.readOnlyVerified || !review.gatewayId || !review.toolName" @click="register">生成停用模板</el-button>
      </template>
    </el-dialog>
  </section>
</template>
<script src="../scripts/components/ExternalApiMarket.js"></script>
<style scoped src="../styles/components/external-api-market.css"></style>
