<template>
  <section ref="workspaceElement" class="exploration-workspace" :class="{'is-resizing':resizing,'chain-collapsed':sidebarCollapsed}" aria-label="AI 数据探索工作空间">
    <header class="exploration-toolbar"><div class="exploration-brand"><strong>数据探索</strong><ChevronRight :size="13" /><span>分析项目</span></div><div class="exploration-toolbar-actions"><button class="exploration-space-switch" type="button" :disabled="busy" aria-label="切换分析项目" @click="showDialog(workspaceDialog)"><span>{{ workspaceBusinessName(space?.title) }}</span><ChevronDown :size="14" /></button><button type="button" :disabled="busy || !space" @click="reload"><RefreshCw :size="14" :class="{'is-spinning':refreshing}" /><span>刷新分析</span></button><button type="button" :disabled="busy || !canvasNode?.receipt?.resultAvailable" @click="saveNode"><Save :size="14" /><span>{{ saving?'保存中':'保存节点' }}</span></button></div></header>
    <div v-if="error || notice" class="exploration-feedback" :class="{'has-error':!!error}" :role="error?'alert':'status'">{{ error || notice }}</div>
    <div v-if="stopTarget" class="exploration-stop-bar" role="status"><span>{{ stopping?'正在停止分析，请等待执行状态确认':'分析正在进行，可以随时停止；已有成果会保留。' }}</span><button type="button" :disabled="stopping" @click="stopAnalysis"><LoaderCircle v-if="stopping" :size="14" class="is-spinning" /><Square v-else :size="13" />{{ stopping?'正在停止':'停止分析' }}</button></div>
    <div class="exploration-body" :style="contentStyle">
      <aside v-show="!sidebarCollapsed" class="exploration-chain-pane"><ExplorationChain :nodes="space?.nodes || []" :selected-id="activeId" :collapsed="collapsedBranches" :running-id="runningSpaceId===space?.id?runningId:''" @select="selectNode" @toggle="toggleBranch" @new-root="startRoot" @collapse="sidebarCollapsed=true" /></aside>
      <div v-if="!sidebarCollapsed" class="exploration-divider" role="separator" aria-label="调整思维链宽度" aria-orientation="vertical" :aria-valuenow="sidebarWidth" :aria-valuemin="200" :aria-valuemax="420" tabindex="0" @pointerdown="startResize" @keydown.left.prevent="resizeBy(-16)" @keydown.right.prevent="resizeBy(16)"></div><div v-else class="exploration-divider-placeholder"></div>
      <main class="exploration-main">
        <div class="exploration-scroll-region">
          <div class="exploration-result-heading"><div><button v-if="sidebarCollapsed" type="button" class="exploration-icon-button" aria-label="展开思维链" @click="sidebarCollapsed=false"><PanelLeftOpen :size="18" /></button><h1>{{ space?heading:'开始数据探索' }}</h1></div><div v-if="canvasNode?.receipt?.resultAvailable" class="exploration-result-actions"><span v-if="report?.status==='PARTIAL'" class="exploration-partial">部分交付</span><button type="button" class="exploration-text-button" @click="showDialog(detailsDialog)"><Info :size="14" />分析说明</button></div></div>
          <section v-if="active && (showingPrevious || !['RUNNING','COMPLETED'].includes(selectedState.code) || active.error || active.receipt?.error || (canvasNode && active.receipt?.terminal===false))" class="exploration-node-state" :data-state="selectedState.code" role="status">
            <LoaderCircle v-if="['RUNNING','STOPPING'].includes(selectedState.code)" :size="16" class="is-spinning" /><Info v-else :size="16" />
            <div><strong>{{ businessNodeTitle(active) }} · {{ selectedState.label }}</strong><p v-if="showingPrevious">画布保留“{{ heading }}”的已有成果，你可以随时切换分析路径。</p><p v-else-if="canvasNode && active.receipt?.terminal===false">已交付阶段成果，最终结论仍在核对。</p><p v-if="active.error || active.receipt?.error">{{ active.error || active.receipt.error }}</p></div>
            <button v-if="!taskRunning && !busy && showingPrevious" type="button" @click="continueFromCanvas">从已有成果重新探索</button><button v-else-if="!taskRunning && !busy && !active.receipt?.resultAvailable && !active.receipt?.terminal" type="button" @click="recover">恢复分析</button>
          </section>
          <ExplorationActivityPanel v-if="active" :key="active.id" :events="active.receipt?.analysisEvents || []" :receipt="active.receipt || {}" :running="['RUNNING','STOPPING'].includes(selectedState.code)" :status="active.receipt?.status || selectedState.code" :started-at="active.receipt?.analysisStartedAt" :finished-at="active.receipt?.analysisFinishedAt" />
          <LiveAnalysisPreview v-if="analysisPreview" :content="analysisPreview" :render-markdown="renderMarkdown" />
          <div v-else-if="loading && !canvasNode" class="exploration-loading" role="status"><LoaderCircle :size="20" class="is-spinning" />正在恢复分析…</div>
          <HtmlReportFrame v-else-if="canvasNode?.receipt?.resultAvailable && report?.htmlReport" :key="canvasNode.id" :report="report.htmlReport">
            <template #fallback>
              <NativeMarkdownReport v-if="report.markdownReport" :report="report" />
              <template v-else>
                <section class="exploration-conclusion"><h2>分析结论</h2><p v-if="summary"><ReportValue :value="summary" /></p><button type="button" class="exploration-text-button" @click="showDialog(detailsDialog)">查看完整说明</button></section>
                <ExplorationDataTable v-if="chartData" :table="chartData" />
              </template>
            </template>
          </HtmlReportFrame>
          <NativeMarkdownReport v-else-if="canvasNode?.receipt?.resultAvailable && report?.markdownReport" :key="canvasNode.id" :report="report" />
          <template v-else-if="canvasNode?.receipt?.resultAvailable">
            <dl v-if="metrics.length" class="exploration-metrics" aria-label="分析指标"><div v-for="metric in metrics.slice(0,4)" :key="metric.id || metric.label"><dt>{{ metric.label }}</dt><dd><span :title="'原始值：'+metric.value"><ReportValue :value="explorationMetricDisplay(metric.value)" /></span> <small>{{ metric.unit }}</small></dd></div></dl>
            <p v-if="metrics.length>4" class="exploration-metric-note">其余 {{ metrics.length-4 }} 项指标可在分析说明中查看。</p>
            <div v-if="charts.length>1" class="exploration-chart-tabs" role="tablist" aria-label="图形分析"><button v-for="chart in charts" :key="chart.id" type="button" role="tab" :aria-selected="currentChart?.id===chart.id" :title="chartDisplayTitle(chart.title)" :class="{selected:currentChart?.id===chart.id}" @click="selectChart(chart.id)">{{ chartDisplayTitle(chart.title) }}</button></div>
            <section v-if="currentChart" class="exploration-chart-card" aria-label="图形分析"><header><h2>{{ chartDisplayTitle(currentChart.title) }}</h2><div><select v-if="currentChart.kind==='plotly'" :value="effectiveChartType" :disabled="busy || !compatibleTypes.length" aria-label="图表类型" @change="chartType(currentChart,$event)"><option value="">原始图表</option><option v-for="type in chartTypes" :key="type.value" :value="type.value" :disabled="!compatibleTypes.includes(type.value)">{{ type.label }}{{ type.value==='pie'&&!compatibleTypes.includes('pie')?'（需单一非负数列）':'' }}</option></select><button type="button" class="exploration-icon-button" aria-label="放大图表" @click="showDialog(chartDialog)"><Maximize2 :size="16" /></button></div></header><KeepAlive :max="8"><PythonReportChart :key="chartKey" :chart="currentChart" :presentation="canvasNode.chartTypes?.[currentChart.id] || ''" compact @ready="chartReady" @point-select="chartSelection" /></KeepAlive></section>
            <section v-else-if="chartData" class="exploration-table-canvas" aria-label="分析数据表"><h2>{{ chartData.title || '分析数据' }}</h2><ExplorationDataTable :key="canvasNode.id+':table'" :table="chartData" /></section>
            <section v-if="currentChart && chartData" class="exploration-data-preview"><header><button type="button" class="exploration-data-toggle" :aria-expanded="tableOpen" @click="tableOpen=!tableOpen"><ChevronDown v-if="tableOpen" :size="15" /><ChevronRight v-else :size="15" /><Table2 :size="15" />数据预览 <small>{{ chartData.rows.length }} 条</small></button><button v-if="tableOpen" type="button" class="exploration-text-button" @click="showDialog(tableDialog)"><Maximize2 :size="13" />展开查看</button></header><ExplorationDataTable v-if="tableOpen" :key="chartKey" :table="chartData" /></section>
            <section class="exploration-conclusion" aria-label="分析结论"><header><h2>分析结论</h2><button type="button" class="exploration-text-button" @click="showDialog(detailsDialog)">查看完整说明</button></header><p>{{ summary || '已取得分析结果，可查看完整说明与证据。' }}</p><ul v-if="report?.validation?.warnings?.length"><li v-for="warning in report.validation.warnings.slice(0,3)" :key="warning">{{ warning }}</li></ul><footer><span>{{ canvasNode.receipt?.terminal===false ? '阶段成果 · 待最终确认' : canvasState.label }}<template v-if="report?.charts?.length"> · {{ report.charts.length }} 个图表</template><template v-if="report?.tables?.length"> · {{ report.tables.length }} 个数据表</template></span><button type="button" :disabled="analyzing || busy || canvasState.code!=='COMPLETED'" @click="continueFromCanvas">从此节点继续探索</button></footer></section>
          </template>
          <div v-else-if="active" class="exploration-empty-result"><Table2 :size="27" /><h2>{{ ['FAILED','CANCELLED'].includes(selectedState.code)?'本次分析未交付成果':'等待首批分析成果' }}</h2><p>{{ ['FAILED','CANCELLED'].includes(selectedState.code)?'原节点与诊断信息已保留，你可以补充资料后开始新的分析。':'节点状态与成果独立保存，已交付的图表、指标或数据表会显示在这里。' }}</p></div>
          <div v-else class="exploration-empty-result"><Table2 :size="29" /><h2>{{ agentAvailable?'从一个问题开始探索':'选择 Agent，开始图形分析' }}</h2><p>{{ agentAvailable?'描述你关心的问题，Agent 将获取已授权数据并生成分析结果。':'先写下关心的问题，在输入框下方选择 Agent；也可以点击黄色小灯泡获取提问灵感。' }}</p><button v-if="!space" type="button" @click="showDialog(workspaceDialog)">选择分析项目</button></div>
        </div>
        <footer class="exploration-input-region">
          <div v-if="taskRunning || active" class="exploration-input-context">
            <span v-if="taskRunning"><LoaderCircle :size="12" class="is-spinning" />{{ stopping?'正在停止分析':'正在分析' }}<button v-if="runningSpaceId===space?.id && runningId!==activeId" type="button" @click="showRunning">查看当前分析</button></span>
            <span v-else-if="active.receipt?.resultAvailable">从“{{ heading }}”继续提问</span>
            <span v-else>补充问题或资料后开始新的分析，原节点保留。</span>
          </div>
          <PromptComposer v-model="question" compact :show-agent-picker="!canContinueLegacy" :agent-required="!canContinueLegacy" show-idea
            :inherited-style-profile="selectedState.code === 'COMPLETED' && active?.receipt?.resultAvailable ? active.reportPresentation?.styleProfile : undefined"
            allow-file-picker :attachments="attachments" @files="addFiles" @retry-file="retryFile" @remove-file="removeFile" :idea-provider="suggestIdeas"
            :idea-context="ideaContext" :reasoning-efforts="codingReasoningEfforts" :reasoning-unavailable-label="canContinueLegacy ? '\u5386\u53f2\u5206\u6790\u4e0d\u9002\u7528' : !selectedAgentId ? '\u8bf7\u5148\u9009\u62e9 Agent' : undefined" :agents="agents" :agents-loading="agentsLoading || busy"
            :selected-agent-id="selectedAgentId" @update:selected-agent-id="selectAgent"
            :show-suggestions="false" :loading="analyzing"
            :input-disabled="busy || ['RUNNING','STOPPING'].includes(selectedState.code)"
            :max-length="200000" :workspace-context="workspaceContext" :conversation-key="space?.id || ''"
            :placeholder="active?.receipt?.resultAvailable ? '基于当前分析继续提问…' : '描述分析问题，上传、拖拽或粘贴补充资料…'" @send="ask" />
        </footer>
      </main>
    </div>
    <Teleport to="body">
      <dialog ref="workspaceDialog" class="exploration-dialog exploration-space-dialog" aria-labelledby="exploration-space-heading" @click="projectMenu=''" @cancel.prevent="closeDialog(workspaceDialog)">
        <header><h2 id="exploration-space-heading">选择分析项目</h2><button type="button" aria-label="关闭分析项目切换" @click="closeDialog(workspaceDialog)"><X :size="18" /></button></header>
        <p v-if="error" class="app-notice app-notice-error" role="alert">{{ error }}</p>
        <div class="exploration-space-options">
          <div v-for="item in spaces" :key="item.id" class="exploration-project-row" :class="{selected:space?.id===item.id}">
            <button class="exploration-project-select" type="button" :disabled="busy" @click="switchSpace(item.id)"><span>{{ workspaceBusinessName(item.title) }}</span><Check v-if="space?.id===item.id" :size="16" /></button>
            <button class="exploration-project-more" type="button" :disabled="busy || (analyzing && space?.id===item.id)" :aria-label="'管理分析项目：'+workspaceBusinessName(item.title)" :aria-expanded="projectMenu===item.id" :aria-controls="'project-actions-'+item.id" @click.stop="projectMenu=projectMenu===item.id?'':item.id" @keydown.esc.stop.prevent="projectMenu=''"><Ellipsis :size="19" /></button>
            <div v-if="projectMenu===item.id" :id="'project-actions-'+item.id" class="exploration-project-actions" aria-label="项目操作" @keydown.esc.stop.prevent="projectMenu=''">
              <button type="button" @click.stop="manageProject(item,'rename')"><Pencil :size="14" />修改名称</button>
              <button type="button" class="is-danger" @click.stop="manageProject(item,'delete')"><Trash2 :size="14" />删除项目</button>
            </div>
          </div>
          <p v-if="!spaces.length" class="exploration-project-empty">暂无分析项目，可以在下方新建。</p>
        </div>
        <form @submit.prevent="create"><h3>新建分析项目</h3><p>用于整理一次分析的思维链、数据和图表，数据访问仍遵循原授权。</p><input v-model="title" aria-label="分析项目名称" maxlength="120" required /><button type="submit" :disabled="busy"><Plus :size="15" />创建分析项目</button></form>
      </dialog>
      <dialog ref="chartDialog" class="exploration-dialog exploration-expanded-dialog" aria-label="图表放大查看" @cancel.prevent="closeDialog(chartDialog)"><header><h2>{{ chartDisplayTitle(currentChart?.title) }}</h2><button type="button" aria-label="关闭图表放大" @click="closeDialog(chartDialog)"><X :size="19" /></button></header><PythonReportChart v-if="expandedChart && currentChart" :key="chartKey" :chart="currentChart" :presentation="canvasNode.chartTypes?.[currentChart.id] || ''" compact /></dialog>
      <dialog ref="tableDialog" class="exploration-dialog exploration-expanded-dialog" aria-label="数据明细展开查看" @cancel.prevent="closeDialog(tableDialog)"><header><h2>分析数据</h2><button type="button" aria-label="关闭数据展开" @click="closeDialog(tableDialog)"><X :size="19" /></button></header><ExplorationDataTable v-if="chartData" :table="chartData" /></dialog>
      <dialog ref="detailsDialog" class="exploration-dialog exploration-details-dialog" aria-label="分析说明" @cancel.prevent="closeDialog(detailsDialog)"><header><h2>分析说明</h2><button type="button" aria-label="关闭分析说明" @click="closeDialog(detailsDialog)"><X :size="19" /></button></header><div class="exploration-details-body"><dl v-if="metrics.length" class="exploration-all-metrics" aria-label="全部指标原始值"><div v-for="metric in metrics" :key="metric.id || metric.label"><dt>{{ metric.label }}</dt><dd><ReportValue :value="metric.value" /> {{ metric.unit }}</dd></div></dl><p v-if="summary"><ReportValue :value="summary" /></p><ul v-if="report?.validation?.warnings?.length"><li v-for="warning in report.validation.warnings" :key="warning">{{ warning }}</li></ul><ReportMarkdown :content="authoredReport" :render-markdown="renderMarkdown" /><details><summary>原始问题</summary><p>{{ canvasNode?.question }}</p></details><details><summary>执行凭据</summary><p>{{ canvasNode?.receipt?.executionMode }} · {{ canvasNode?.receipt?.taskId }}</p><ul><li v-for="reference in canvasNode?.receipt?.evidenceRefs || []" :key="reference">{{ reference }}</li></ul></details></div></dialog>
    </Teleport>
    <AppConfirmDialog v-if="projectAction" :title="projectAction.kind==='rename'?'修改分析项目名称':'删除分析项目'" :confirm-label="projectAction.kind==='rename'?'保存修改':'确认删除'" :busy-label="projectAction.kind==='rename'?'保存中…':'删除中…'" :tone="projectAction.kind==='rename'?'primary':'danger'" :busy="projectActionBusy" @cancel="cancelProjectAction" @confirm="submitProjectAction">
      <template v-if="projectAction.kind==='rename'"><p><label for="exploration-project-name">分析项目名称</label></p><input id="exploration-project-name" v-model="projectName" class="exploration-project-name" maxlength="120" autofocus :disabled="projectActionBusy" @input="projectActionError=''" @keydown.enter.prevent="submitProjectAction" /></template>
      <p v-else>确认删除“{{ workspaceBusinessName(projectAction.state.title) }}”？删除后将移除该项目及其全部思维链，无法恢复。原始文件和独立执行记录会保留。</p>
      <p v-if="projectActionError" class="app-confirm-error" role="alert">{{ projectActionError }}</p>
    </AppConfirmDialog>
  </section>
</template>
<script src="../js/views/DataExplorationView.js"></script>
<style scoped src="../styles/pages/data-exploration.css"></style>
