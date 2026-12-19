<template>
  <section v-loading="busy" class="workspace-panel external-market">
    <header class="panel-heading">
      <div>
        <h2>交易日历与工作日历</h2>
        <p>按自然日查询交易日和工作日。两张日历分别维护，未覆盖的日期显示未知。</p>
      </div>
      <div v-if="admin" class="panel-actions">
        <el-button @click="refresh">刷新</el-button>
        <el-button @click="download(false)">下载 Excel 模板</el-button>
        <el-button :disabled="!current?.state.revision" @click="download(true)">导出 Excel</el-button>
        <el-button type="primary" :disabled="!current" @click="open">导入与同步</el-button>
      </div>
    </header>
    <template v-if="current">
      <el-alert v-if="current.state.status==='FAILED'" :closable="false" type="error" title="定时同步失败，已保留上次成功数据。请检查资产权限和源表。" />
      <el-descriptions :column="2" border>
        <el-descriptions-item label="交易日历">{{ range(current.trading) }}</el-descriptions-item>
        <el-descriptions-item label="工作日历">{{ range(current.working) }}</el-descriptions-item>
        <el-descriptions-item label="最近更新">{{ modes[current.state.mode] }} {{ current.state.updated?new Date(current.state.updated).toLocaleString():'' }}</el-descriptions-item>
        <el-descriptions-item label="同步周期">{{ current.state.source.minutes?'每 '+current.state.source.minutes+' 分钟':'仅手动' }}</el-descriptions-item>
      </el-descriptions>
    </template>
    <div class="market-toolbar">
      <el-date-picker v-model="date" value-format="YYYY-MM-DD" placeholder="默认今天" @change="decision=null" />
      <el-button @click="check">查询日期</el-button>
      <span v-if="decision">{{ decision.date }} · 交易日 {{ decision.mappedTradingDay ?? '未知' }} · 工作日 {{ decision.mappedWorkday ?? '未知' }}</span>
    </div>
    <div class="market-toolbar">
      <el-select v-model="functionName" @change="value=''">
        <el-option v-for="fn in functions" :key="fn" :label="fn" :value="fn" />
      </el-select>
      <el-button @click="test">测试函数</el-button><strong>{{ value }}</strong>
    </div>
    <el-dialog v-model="editing" title="导入与同步日历" width="min(690px,94vw)" append-to-body destroy-on-close @closed="file=null">
      <el-form label-position="top" :disabled="busy">
        <el-form-item label="接入方式">
          <el-radio-group v-model="mode">
            <el-radio-button value="DB">数据库同步</el-radio-button>
            <el-radio-button value="SQL">SQL 文件导入</el-radio-button>
            <el-radio-button value="EXCEL">Excel 导入</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <template v-if="mode==='DB'">
          <el-form-item label="数据库资产">
            <el-select v-model="form.assetId" filterable>
              <el-option v-for="a in assets" :key="a.id" :label="a.name" :value="a.id" />
            </el-select>
          </el-form-item>
          <ImportDatabase v-model="form.database" :asset-id="form.assetId" @error="$emit('error',$event)" />
          <p>同步 t_ld_trading_calendar 和 t_ld_working_calendar。两张表均通过校验后，全量替换内置日历。</p>
          <el-form-item label="自动同步间隔（分钟，0 为仅手动）"><el-input-number v-model="form.minutes" :min="0" :max="10080" :precision="0" /></el-form-item>
        </template>
        <template v-else>
          <el-form-item label="目标表" required>
            <el-select v-model="target" placeholder="请选择一张日历表" :disabled="busy">
              <el-option label="交易日历 · t_ld_trading_calendar" value="t_ld_trading_calendar" />
              <el-option label="工作日历 · t_ld_working_calendar" value="t_ld_working_calendar" />
            </el-select>
          </el-form-item>
          <p v-if="mode==='SQL'">UTF-8 文件仅允许所选表的 INSERT INTO … VALUES。省略列名时按模板顺序提供全部九列。</p>
          <p v-else><el-button link type="primary" @click="download(false,target)" :disabled="!target">下载单表模板</el-button> 仅读取选中的工作表。保留工作表名称和表头，日期填写 yyyyMMdd 整数。</p>
          <div v-if="target" class="import-picker" @dragover.prevent @drop.prevent="!busy && choose($event.dataTransfer.files)">
            <input ref="picker" hidden type="file" :accept="extension" @change="choose($event.target.files)" />
            <el-button type="primary" plain @click="$refs.picker.click()">{{ file?'更换文件':'选择文件' }}</el-button>
            <div class="import-info"><strong>{{ file?.name || '或拖入文件' }}</strong><span>{{ extension }} · 上限 5 MB</span></div>
            <el-button v-if="file" link type="danger" @click="file=null;preview=null">移除</el-button>
          </div>
          <p>可按连续日期分文件导入，只更新所选表中提交的日期。导入后暂停数据库定时同步。</p>
        </template>
        <el-alert v-if="preview" type="success" :closable="false" title="源数据校验通过">
          <p>交易日历 · {{ range(preview.trading) }}</p><p>工作日历 · {{ range(preview.working) }}</p>
        </el-alert>
      </el-form>
      <template #footer>
        <el-button @click="editing=false">取消</el-button>
        <el-button :disabled="!ready || busy" @click="submit(true)">校验数据</el-button>
        <el-button type="primary" :disabled="!preview || !ready" :loading="busy" @click="submit(false)">{{ mode==='DB'?'确认同步':'确认导入' }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>
<script src="../scripts/components/CalendarImport.js"></script>
<style scoped src="../styles/components/external-api-market.css"></style>
