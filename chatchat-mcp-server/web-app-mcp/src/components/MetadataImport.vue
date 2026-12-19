<template>
  <section v-loading="busy" class="workspace-panel external-market">
    <header class="panel-heading">
      <div>
        <h2>元数据导入</h2>
        <p>导入数据源、表和字段描述。导入后仅管理员可预览，绑定已登记的资产后可供授权探索。</p>
      </div>
      <div>
        <el-button @click="template()">下载 Excel 模板</el-button>
        <el-button type="primary" @click="open(false)">新增来源</el-button>
      </div>
    </header>
    <el-empty v-if="!current" description="暂无外部元数据，可从数据库、SQL 文件或 Excel 导入" />
    <template v-else>
      <div class="market-toolbar">
        <el-select v-model="id" filterable placeholder="元数据来源" @change="run(load)">
          <el-option v-for="b in batches" :key="b.id" :value="b.id" :label="[b.config.name,b.config.database,formats[b.config.format]].filter(Boolean).join(' · ')" />
        </el-select>
        <template v-if="current.config.format==='DB'">
          <el-button @click="action('/sync','POST')">立即同步</el-button>
          <el-input-number v-model="minutes" :min="0" :max="10080" :precision="0" />
          <span>分钟，0 为暂停</span>
          <el-button @click="action('/schedule?minutes='+minutes,'PUT')">保存周期</el-button>
        </template>
        <el-button v-else @click="open(true)">继续导入</el-button>
        <el-popconfirm title="移除此外部快照及探索绑定？已登记资产不受影响。" @confirm="action('','DELETE')">
          <template #reference><el-button type="danger" plain>移除来源</el-button></template>
        </el-popconfirm>
      </div>
      <el-alert :closable="false" :type="current.status==='FAILED'?'error':'info'"
        :title="(current.status==='FAILED'?'同步失败，保留上次索引':'已索引')+' · '+new Date(current.updated).toLocaleString()+' · '+current.sources+' 个数据源 / '+current.tables+' 张表 / '+current.fields+' 个字段'" />
      <div class="market-toolbar">
        <el-select v-model="sid" filterable placeholder="选择外部数据源" @change="query='';run(()=>search(1))">
          <el-option v-for="s in sources" :key="s.sid" :value="s.sid" :label="s.info.name+' · '+s.info.type+' · '+s.sid" />
        </el-select>
        <template v-if="source">
          <el-tag v-if="source.info.status!=='0'" type="danger">源端禁用</el-tag>
          <template v-else-if="source.asset">
            <el-tag>绑定资产 {{ source.asset }}</el-tag>
            <el-button @click="action('/'+sid+'/binding','DELETE')">解除绑定</el-button>
          </template>
          <template v-else>
            <el-tag type="info">仅管理员预览</el-tag>
            <el-button @click="$emit('assets')">登记数据库资产</el-button>
            <el-button type="primary" plain @click="bindDialog">绑定探索</el-button>
          </template>
        </template>
      </div>
      <p>{{ source?.info.description }}</p>
      <div class="market-toolbar">
        <el-input v-model.trim="query" placeholder="搜索表名、字段或注释" clearable @keyup.enter="run(()=>search(1))" @clear="run(()=>search(1))" />
        <el-button @click="run(()=>search(1))">检索</el-button>
      </div>
      <el-table :data="rows" stripe empty-text="暂无匹配的表">
        <el-table-column type="expand">
          <template #default="{row}">
            <el-table :data="row.fields" max-height="380" border>
              <el-table-column prop="name" label="字段名称" />
              <el-table-column prop="data_type" label="数据类型" />
              <el-table-column prop="length" label="长度" width="90" />
              <el-table-column label="主键" width="80"><template #default="{row:f}">{{ f.is_primary_key==='0'?'是':f.is_primary_key==='1'?'否':'—' }}</template></el-table-column>
              <el-table-column label="字段说明"><template #default="{row:f}">{{ f.column_comment || f.comment || f.description }}</template></el-table-column>
            </el-table>
          </template>
        </el-table-column>
        <el-table-column prop="table.db_name" label="数据库" />
        <el-table-column prop="table.schema_name" label="模式" />
        <el-table-column prop="table.name" label="表或视图" min-width="160" />
        <el-table-column label="说明" min-width="180"><template #default="{row}">{{ row.table.table_comment || row.table.comment || row.table.description }}</template></el-table-column>
        <el-table-column label="字段数" width="90"><template #default="{row}">{{ row.fields.length }}</template></el-table-column>
        <el-table-column label="状态" width="90"><template #default="{row}">{{ row.table.status==='0'?'正常':'禁用' }}</template></el-table-column>
      </el-table>
      <div class="market-toolbar">
        <el-button :disabled="page===1" @click="run(()=>search(page-1))">上一页</el-button>
        第 {{ page }} 页
        <el-button :disabled="rows.length<20 || page>=1000" @click="run(()=>search(page+1))">下一页</el-button>
      </div>
    </template>
    <el-dialog v-model="editing" title="导入外部元数据" width="min(680px,94vw)" append-to-body destroy-on-close @closed="file=null">
      <el-form label-position="top">
        <el-form-item label="来源名称"><el-input v-model.trim="form.name" :disabled="replacing" maxlength="100" /></el-form-item>
        <el-form-item label="接入方式">
          <el-radio-group v-model="form.format" @change="file=null">
            <el-radio-button v-if="!replacing" value="DB">数据库同步</el-radio-button>
            <el-radio-button value="SQL">SQL 文件导入</el-radio-button>
            <el-radio-button value="EXCEL">Excel 导入</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <template v-if="form.format==='DB'">
          <el-form-item label="存放元数据的只读数据库资产">
            <el-select v-model="form.assetId" filterable>
              <el-option v-for="a in assets" :key="a.id" :label="a.name" :value="a.id" />
            </el-select>
          </el-form-item>
          <ImportDatabase v-model="form.database" :asset-id="form.assetId" @error="$emit('error',$event)" />
          <div class="market-fields">
            <el-form-item v-for="(label,i) in tableLabels" :key="label" :label="label">
              <el-input v-model.trim="form.tables[i]" />
            </el-form-item>
          </div>
          <el-form-item label="自动同步间隔（分钟，0 为仅手动）"><el-input-number v-model="form.minutes" :min="0" :max="10080" :precision="0" /></el-form-item>
          <p>可使用同列名视图。数据库只读取 Excel 模板所列字段。</p>
        </template>
        <template v-else>
          <el-form-item label="目标表" required>
            <el-select v-model="form.target" placeholder="请选择一张元数据表" :disabled="busy" @change="file=null">
              <el-option v-for="(table,i) in ['ld_datasource','ld_rs_table','ld_rs_table_column']" :key="table"
                :value="table" :label="tableLabels[i]+' · '+table" :disabled="i>0 && (!replacing || (i===2 && !current?.tables))" />
            </el-select>
          </el-form-item>
          <p>先导入数据源，再在同一来源点击「继续导入」，依次添加数据表和字段。相同 ID 更新，未提交的记录保留。</p>
          <p v-if="form.format==='SQL'">仅支持所选表带列名的 INSERT INTO … VALUES，使用 UTF-8 文件。</p>
          <p v-else>仅读取所选工作表，保留表头，长 ID 使用文本。<el-button type="primary" link :disabled="!form.target" @click="template(form.target)">下载单表模板</el-button></p>
          <div v-if="form.target" class="import-picker" @dragover.prevent @drop.prevent="!busy && choose($event.dataTransfer.files)">
            <input ref="picker" hidden type="file" :accept="extension" @change="choose($event.target.files)" />
            <el-button type="primary" plain @click="$refs.picker.click()">{{ file?'更换文件':'选择文件' }}</el-button>
            <div class="import-info"><strong>{{ file?.name || '或将文件拖到此处' }}</strong><span>{{ extension }} · 上限 5 MB</span></div>
            <el-button v-if="file" link type="danger" @click="file=null">移除</el-button>
          </div>
        </template>
        <el-alert :closable="false" title="请勿上传密码、证书或连接配置。内容变化后需重新绑定探索。" />
      </el-form>
      <template #footer>
        <el-button @click="editing=false">取消</el-button>
        <el-button type="primary" :loading="busy" :disabled="!ready" @click="submit">导入并索引</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="binding" title="绑定探索" width="min(540px,94vw)" append-to-body destroy-on-close @closed="credentials={}">
      <p>请核对 {{ source?.info.name }} 对应的已启用资产。绑定后探索使用导入快照，实采和执行仍使用平台登记的连接。</p>
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="数据库资产（请先设置明确的数据库或库.模式范围）">
          <el-select v-model="credentials.assetId" filterable>
            <el-option v-for="a in assets" :key="a.id" :label="a.name+' · '+a.type+' · '+(a.scope.join(', ') || '未配置范围')" :value="a.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="重新输入平台登记的数据库密码"><el-input v-model="credentials.password" type="password" autocomplete="new-password" /></el-form-item>
      </el-form>
      <template #footer><el-button @click="binding=false">取消</el-button>
        <el-button type="primary" :disabled="!credentials.assetId || !credentials.password" :loading="busy" @click="bind">确认绑定</el-button>
      </template>
    </el-dialog>
  </section>
</template>
<script src="../scripts/components/MetadataImport.js"></script>
<style scoped src="../styles/components/external-api-market.css"></style>
