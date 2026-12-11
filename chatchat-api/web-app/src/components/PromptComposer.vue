<template>
  <section class="prompt-card" :class="{'prompt-compact':compact, 'prompt-simple-tools': simpleTools}" @dragover="handleDragOver" @drop="handleDrop" @keydown.esc="closeIdeas">
    <div v-if="showSuggestions" class="prompt-suggestions">
      <span class="prompt-suggestions-label">快捷问题</span>
      <button
        v-for="suggestion in suggestions"
        :key="suggestion"
        type="button"
        @click="$emit('pick', suggestion)"
      >
        {{ suggestion }}
      </button>
    </div>

    <form class="composer-box" @submit.prevent="handlePrimaryAction">
      <div v-if="businessReferencesEnabled" class="business-reference-bar">
        <button type="button" :disabled="loading || inputDisabled" aria-label="添加技能或文档"
          :aria-expanded="mention !== null" @click="openReferences">@ 添加资料</button>
        <button v-for="item in selectedReferences" :key="item.type + ':' + item.id" type="button"
          :aria-label="'移除 ' + item.name" :disabled="loading" @click="removeReference(item)">
          {{ item.type === 'skills' ? '技能' : '知识库' }} · {{ item.name }} ×
        </button>
        <BusinessReferencePicker v-if="mention" ref="referencePicker" :keyword="mention.keyword"
          :workspace-context="workspaceContext" @select="addReference" />
        <small v-if="referenceError" role="status">{{ referenceError }}</small>
      </div>
      <textarea
        ref="composerTextarea"
        v-model="draft"
        rows="2"
        :disabled="loading || inputDisabled"
        :placeholder="placeholder"
        :maxlength="compact ? maxLength : undefined"
        :aria-label="compact || simpleTools ? placeholder : undefined"
        @input="handleDraftInput"
        @paste="handlePaste"
        @keydown.enter.exact="handleEnter"
        @keydown.down="moveReference($event, 1)"
        @keydown.up="moveReference($event, -1)"
        @keydown.esc="mention = null"
      ></textarea>
      <p v-if="longText" class="composer-file-notice"
        >超过 8,000 字，发送时将完整内容保存为 Markdown 文件并分析。</p
      >
      <ul v-if="attachments.length" class="composer-attachments" aria-label="本次分析附件">
        <li v-for="file in attachments" :key="file.clientId">
          <span
            >{{ file.name }} ·
            {{
              file.state === "uploading"
                ? "正在保存到用户空间"
                : file.state === "failed"
                  ? "上传失败"
                  : "已保存到用户空间"
            }}</span
          >
          <span v-if="file.error" role="alert">{{ file.error }}</span>
          <button
            v-if="file.state === 'failed'"
            type="button"
            :disabled="loading"
            @click="$emit('retry-file', file.clientId)"
            >重试</button
          >
          <button
            type="button"
            :disabled="loading"
            aria-label="移除附件"
            @click="$emit('remove-file', file.clientId)"
            >×</button
          >
        </li>
      </ul>

      <div v-if="!compact" class="composer-toolbar">
        <div class="composer-toolbar-group mode-group">
          <span v-if="!simpleTools" class="toolbar-group-label">当前模式</span>
          <label class="agent-picker" :class="{ active: selectedAgentId, loading: agentsLoading }">
            <Bot class="tool-icon" :size="16" stroke-width="1.9" />
            <span>{{ agentSelectLabel }}</span>
            <select
              :value="selectedAgentId"
              :disabled="agentsLoading || loading"
              aria-label="选择 Agent"
              @change="updateSelectedAgent"
            >
              <option v-for="agent in agentOptions" :key="agent.id || 'general'" :value="agent.id">
                {{ agent.name }}{{ agent.documentWorkflow ? " · 文档工作流" : "" }}
              </option>
            </select>
          </label>
        </div>
        <button v-if="simpleTools" type="button" class="tool-button" :aria-expanded="toolsOpen"
          @click="toolsOpen = !toolsOpen">
          更多选项 <ChevronDown :size="13" aria-hidden="true" />
        </button>
        <div v-show="!simpleTools || toolsOpen" class="composer-extra-tools">
        <CodingReasoningSelect toolbar class="composer-option-control" :efforts="reasoningEfforts" :value="selectedReasoning"
          :disabled="loading || inputDisabled" :unavailable-label="reasoningUnavailableLabel" @change="changeReasoning" />
        <slot name="collaboration-mode" />
        <button
          v-if="!compact"
          type="button"
          role="switch"
          aria-label="图文报告"
          :aria-checked="visualReportSelected"
          class="tool-button visual-report-toggle"
          :class="{ active: visualReportSelected }"
          :disabled="loading"
          :title="visualReportTitle"
          @click="reportMode = reportMode === 'visual' ? 'off' : 'visual'"
          ><FileText :size="14" stroke-width="2" />{{ visualReportSelected ? '图文报告 · 已启用' : '图文报告' }}</button
        >
        <label v-if="!compact && agentRequired" class="knowledge-source-note" title="仅对本次提交启用 Agent 已获授权的数据资源，不增加权限">
          <input v-model="resourceExplorationApproved" type="checkbox" /> 本次明确使用已授权资料
        </label>
        <details v-if="!compact && reportMode === 'visual'" class="report-layout-settings">
          <summary>报告排版</summary>
          <div>
            <label>图形场景<select v-model="reportPresentation.styleProfile" :disabled="loading" aria-label="图形场景与配色">
              <option v-for="scenario in chartScenarios" :key="scenario.value" :value="scenario.value">{{ scenario.label }}</option>
            </select></label>
            <label
              >排版策略<select
                v-model="reportPresentation.strategy"
                :disabled="loading"
                aria-label="报告排版策略"
                ><option value="auto">智能自适应</option
                ><option value="template">指定模板</option
                ><option value="concise">简洁报告</option></select
              ></label
            >
            <label v-if="reportPresentation.strategy === 'template'"
              >模板<select
                v-model="reportPresentation.template"
                :disabled="loading"
                aria-label="报告模板"
                ><option value="briefing">结论优先</option
                ><option value="evidence-first">证据优先</option></select
              ></label
            >
            <label
              >内容密度<select
                v-model="reportPresentation.density"
                :disabled="loading"
                aria-label="报告内容密度"
                ><option value="comfortable">舒适</option
                ><option value="compact">紧凑</option></select
              ></label
            >
            <label
              ><input
                v-model="reportPresentation.autoCharts"
                :disabled="loading"
                type="checkbox"
              />自动图表</label
            >
            <label
              ><input
                v-model="reportPresentation.autoImages"
                :disabled="loading"
                type="checkbox"
              />自动配图</label
            >
            <label>图表输出 <span tabindex="0" aria-label="输出模式说明"
              title="Markdown + PNG 适合大多数数据分析报告。HTML + PNG 使用 HTML 排版与静态图片。HTML + JS 支持交互，可能需要更多生成时间及模型资源。">ⓘ</span>
              <select v-model="reportPresentation.chartOutputMode" :disabled="loading" aria-label="图表输出">
                <option value="MARKDOWN_PNG">Markdown + PNG（推荐）</option>
                <option value="HTML_PNG">HTML + PNG</option>
                <option value="HTML_JS">HTML + JS</option>
              </select>
            </label>
            <small>根据真实分析选择内容与顺序；默认采用 Markdown + PNG 图文展示方式，没有有效数据时不生成图表。设置用于后续报告。</small>
          </div>
        </details>
        <button v-if="showIdea" type="button" class="composer-idea-button" aria-label="提问灵感" :aria-expanded="ideasOpen" :disabled="loading || inputDisabled || attachments.some(f=>f.state!=='ready')" title="结合当前对话生成提问建议" @click="toggleIdeas"><LoaderCircle v-if="ideasLoading" :size="17" class="composer-idea-spinner" aria-hidden="true" /><Lightbulb v-else :size="17" stroke-width="1.9" /><span>{{ ideasLoading ? '思考中' : '灵感' }}</span></button>
        <div v-if="!compact && documentWorkflowActive" class="composer-toolbar-group tool-group">
          <span v-if="documentWorkflowActive" class="workflow-badge">
            <FileText :size="14" stroke-width="2" />
            文档工作流
          </span>
        </div>
        </div>
      </div>

      <div v-if="compact || allowFilePicker" class="composer-idea-control">
        <CodingReasoningSelect v-if="compact" toolbar class="composer-option-control" :efforts="reasoningEfforts" :value="selectedReasoning"
          :disabled="loading || inputDisabled" :unavailable-label="reasoningUnavailableLabel" @change="changeReasoning" />
        <slot v-if="compact" name="collaboration-mode" />
        <ToolbarOptionPicker v-if="compact" class="composer-option-control" label="图形场景"
          :options="chartScenarios" :value="activeChartScenario" :min-width="218" :disabled="loading || inputDisabled"
          hint="用于后续生成的分析。金额和类别比较不按涨跌着色。" @change="changeChartScenario">
          <template #icon><ChartColumn :size="15" aria-hidden="true" /></template>
        </ToolbarOptionPicker>
        <template v-if="allowFilePicker"><input ref="attachmentInput" type="file" multiple class="composer-file-input" accept=".pdf,.docx,.xlsx,.csv,.parquet,.txt,.md,.json,.jsonl,.png,.jpg,.jpeg,.webp,.gif" aria-label="选择补充资料" :disabled="loading || inputDisabled" @change="pickFiles" /><button type="button" class="composer-attach-button" aria-label="添加补充资料" :disabled="loading || inputDisabled" @click="$refs.attachmentInput.click()"><Paperclip :size="17" />补充资料</button></template>
        <button v-if="showIdea && compact" type="button" class="composer-idea-button" aria-label="提问灵感" :aria-expanded="ideasOpen" :disabled="loading || inputDisabled || attachments.some(f=>f.state!=='ready')" title="结合当前分析生成提问建议" @click="toggleIdeas">
          <LoaderCircle v-if="ideasLoading" :size="19" class="composer-idea-spinner" aria-hidden="true" /><Lightbulb v-else :size="19" stroke-width="1.9" /><span>{{ ideasLoading ? '思考中' : '灵感' }}</span>
        </button>
      </div>
      <button
        class="send-button"
        :class="{ stopping: loading && stopAvailable }"
        type="submit"
        :aria-label="primaryButtonLabel"
        :title="primaryButtonLabel"
        :disabled="primaryButtonDisabled"
      >
        <XCircle v-if="loading && stopAvailable" :size="18" stroke-width="2.3" />
        <Send v-else :size="18" stroke-width="2" />
      </button>
    </form>
    <div v-if="compact && showAgentPicker" class="composer-agent-footer">
      <label class="agent-picker" :class="{active:selectedAgentId,loading:agentsLoading}">
        <Bot :size="16" stroke-width="1.8" /><span :title="agentSelectLabel">{{ agentSelectLabel }}</span><ChevronDown :size="14" />
        <select :value="selectedAgentId" :disabled="agentsLoading || loading" aria-label="选择 Agent" @change="updateSelectedAgent">
          <option v-for="agent in agentOptions" :key="agent.id || 'general'" :value="agent.id">{{ agent.name }}</option>
        </select>
      </label>
      <span class="composer-keyboard-hint">Shift + Enter 换行</span>
    </div>
    <section v-if="showIdea && ideasOpen" class="composer-ideas" aria-label="提问建议" :aria-busy="ideasLoading" :data-request-state="ideasLoading ? 'pending' : ideaError ? 'failed' : 'succeeded'">
      <header><div><strong><Lightbulb :size="17" />提问灵感</strong><p>结合当前上下文、输入与补充资料生成，选择后可继续修改。</p></div><button type="button" aria-label="关闭提问建议" @click="closeIdeas"><X :size="17" /></button></header>
      <p v-if="ideasLoading" role="status" aria-live="polite" class="composer-idea-status"><LoaderCircle :size="18" class="composer-idea-spinner" aria-hidden="true" /><span><strong>模型思考中</strong><br />已请求模型，正在结合当前情况生成建议，请稍候…</span></p>
      <p v-else-if="!ideaError && ideas.length" role="status" class="composer-idea-status">已生成 {{ ideas.length }} 条建议</p>
      <OpenCodeActivityLog v-if="ideasLoading" :rows="ideaActivity" />
      <p v-if="ideaError" class="composer-idea-error" role="alert">{{ ideaError }}</p>
      <button v-for="idea in ideas" :key="idea.title" type="button" class="composer-idea-option" @click="applyIdea(idea)"><strong>{{ idea.title }}</strong><span>{{ idea.prompt }}</span></button>
      <button v-if="!ideasLoading" type="button" class="composer-idea-refresh" @click="generateIdeas">{{ ideaError ? '重新生成' : '换一组建议' }}</button>
      <small>仅帮助组织问题；确认并发送后才会开始分析。</small>
    </section>
  </section>
</template>

<script src="../js/components/PromptComposer.js"></script>
<style scoped src="../styles/components/prompt-composer.css"></style>
