<template>
  <section class="feature-view skill-hub-view agent-workshop-view">
    <header class="agent-workshop-header">
      <div>
        <p>Agent管理</p>
        <span class="agent-management-intro"
          >为 Agent 选择系统工具、业务工具、知识和领域技能，设置它可以完成的业务任务。</span
        >
      </div>
    </header>

    <section class="agent-summary">
      <article>
        <span>Agent总数</span>
        <strong>{{ summary.agentCount || 0 }}</strong>
      </article>
      <article>
        <span>自定义</span>
        <strong>{{ summary.customCount || 0 }}</strong>
      </article>
      <article>
        <span>已发布</span>
        <strong>{{ summary.publishedCount || 0 }}</strong>
      </article>
      <article>
        <span>未上架</span>
        <strong>{{ summary.unpublishedCount || 0 }}</strong>
      </article>
      <article>
        <span>可选业务工具</span>
        <strong>{{ summary.registeredMcpToolCount || 0 }}</strong>
      </article>
    </section>

    <section class="agent-list-controls">
      <header>
        <div>
          <strong>Agent列表</strong>
          <span>{{ agentTotal }} / {{ summary.agentCount || 0 }} 个</span>
        </div>
        <div class="agent-light-actions">
          <button type="button" class="primary-button" @click="openCreateDialog">新增Agent</button>

          <button type="button" class="light-button" @click="openImportDialog">批量导入</button>
          <button
            type="button"
            class="light-button"
            :disabled="selectedAgentCount === 0"
            @click="exportAgentsAsJson"
          >
            导出已选JSON（{{ selectedAgentCount }}）
          </button>
          <button
            type="button"
            class="light-button"
            :disabled="selectedAgentCount === 0"
            @click="exportAgentsAsTable"
          >
            导出已选表格（{{ selectedAgentCount }}）
          </button>
          <button
            v-if="selectedAgentCount"
            type="button"
            class="light-button"
            @click="clearAgentExportSelection"
          >
            清除勾选
          </button>
          <button type="button" class="light-button" :disabled="loading" @click="refreshAgentList">
            {{ loading ? "刷新中" : "刷新" }}
          </button>
        </div>
      </header>

      <div class="agent-list-filters">
        <label class="agent-search-field">
          <span>检索Agent</span>
          <input v-model.trim="searchQuery" type="search" placeholder="名称、场景、标签或工具" />
        </label>
        <label>
          <span>分类</span>
          <select v-model="agentCategoryFilter">
            <option
              v-for="option in agentCategoryOptions"
              :key="option.value"
              :value="option.value"
            >
              {{ option.label }}
            </option>
          </select>
        </label>
        <label>
          <span>状态</span>
          <select v-model="agentStatusFilter">
            <option v-for="option in agentStatusOptions" :key="option.value" :value="option.value">
              {{ option.label }}
            </option>
          </select>
        </label>
        <label>
          <span>模型</span>
          <select v-model="agentModelFilter">
            <option v-for="option in agentModelOptions" :key="option.value" :value="option.value">
              {{ option.label }}
            </option>
          </select>
        </label>
        <button
          v-if="hasActiveAgentFilters"
          type="button"
          class="light-button"
          @click="resetAgentFilters"
        >
          重置筛选
        </button>
      </div>
    </section>

    <p v-if="error" class="agent-error">{{ error }}</p>
    <p v-else-if="loading && agents.length === 0" class="agent-empty">正在加载后端Agent配置...</p>
    <p v-else-if="(summary.agentCount || 0) === 0" class="agent-empty"
      >暂无Agent配置，请先新增或接入一个。</p
    >
    <p v-else-if="agentTotal === 0" class="agent-empty">没有匹配的Agent，请换一个关键词。</p>

    <div v-else class="feature-grid">
      <article
        v-for="agent in paginatedAgents"
        :key="agent.id"
        class="feature-card agent-card"
        :class="{ 'export-selected': isAgentSelectedForExport(agent) }"
      >
        <label class="agent-export-select">
          <input
            type="checkbox"
            :checked="isAgentSelectedForExport(agent)"
            :aria-label="`选择导出 ${agent.name || agent.id}`"
            :title="`选择导出 ${agent.name || agent.id}`"
            @change="setAgentExportSelection(agent, $event.target.checked)"
          />
        </label>
        <div class="agent-card-head">
          <span>{{ agent.shortName || agentBadge(agent) }}</span>
          <div>
            <h2>{{ agent.name }}</h2>
            <small>{{ agent.status }}</small>
          </div>
          <strong :class="{ off: agent.marketStatus !== 'published' }">{{
            agent.marketStatusLabel || "未发布"
          }}</strong>
        </div>
        <p>{{ agent.description || "暂无业务描述。" }}</p>

        <section v-if="previewList(agent.usageScenarios, 3).length" class="agent-block">
          <strong>业务场景</strong>
          <ul>
            <li
              v-for="scenario in previewList(agent.usageScenarios, 3)"
              :key="`${agent.id}-${scenario}`"
            >
              {{ scenario }}
            </li>
          </ul>
        </section>

        <div
          v-if="agent.defaultAgent || agent.defaultDataAsset?.enabled || agent.skillTags?.length"
          class="agent-tags"
        >
          <span v-if="agent.defaultAgent" class="agent-default-tag">默认Agent</span>
          <span v-if="agent.defaultDataAsset?.enabled" class="agent-default-asset-tag">
            绑定资产：{{ agent.defaultDataAsset.assetName || agent.defaultDataAsset.assetId }}
          </span>
          <span v-for="tag in agent.skillTags" :key="`${agent.id}-${tag}`">{{ tag }}</span>
        </div>

        <dl class="agent-meta">
          <div>
            <dt>模式</dt>
            <dd>{{ agent.defaultMode || "-" }}</dd>
          </div>
          <div>
            <dt>模型</dt>
            <dd>{{ agent.modelName || defaultModelName() || "默认模型" }}</dd>
          </div>
          <div>
            <dt>环境</dt>
            <dd>{{ agentRuntimeEnvironmentLabel(agent) }}</dd>
          </div>
          <div>
            <dt>工具</dt>
            <dd>{{ toolCountLabel(agent) }}</dd>
          </div>
          <div>
            <dt>文档</dt>
            <dd>{{ documentCountLabel(agent) }}</dd>
          </div>
        </dl>

        <div v-if="previewList(agent.resolvedToolNames, 4).length" class="agent-tool-list">
          <span
            v-for="tool in previewList(agent.resolvedToolNames, 4)"
            :key="`${agent.id}-${tool}`"
            >{{ tool }}</span
          >
        </div>

        <div class="agent-card-actions">
          <button
            v-if="chatAvailable && agent.marketStatus === 'published'"
            type="button"
            class="secondary-button"
            @click="
              $emit('select-agent', { agentId: agent.id, title: agent.name, newSession: true })
            "
            >对话使用</button
          >
          <button type="button" class="secondary-button" @click="openEditDialog(agent)"
            >设置</button
          >
          <button
            v-if="!agent.defaultAgent"
            type="button"
            class="secondary-button"
            :disabled="saving"
            @click="setDefaultAgent(agent)"
          >
            设为默认
          </button>
          <button
            v-if="agent.marketStatus !== 'published'"
            type="button"
            class="primary-button"
            :disabled="saving"
            @click="publishAgent(agent)"
          >
            发布能力
          </button>
          <button
            v-else
            type="button"
            class="secondary-button"
            :disabled="saving"
            @click="recallAgent(agent)"
          >
            回收能力
          </button>
          <button
            v-if="isPlatformAdmin && agent.marketStatus === 'published'"
            type="button"
            class="secondary-button"
            :disabled="curlExampleLoading"
            @click="openCurlExample(agent)"
          >
            API
          </button>
          <button v-if="agent.defaultAgent" type="button" class="secondary-button" disabled>
            默认不可删
          </button>
          <button
            v-else-if="!agent.builtin"
            type="button"
            class="danger-button"
            :disabled="saving"
            @click="removeAgent(agent)"
          >
            删除
          </button>
        </div>
      </article>
    </div>

    <nav v-if="agentTotal > agentPageSize" class="agent-pagination" aria-label="Agent分页">
      <span>第 {{ agentPage }} / {{ totalAgentPages }} 页，每页 {{ agentPageSize }} 个</span>
      <div>
        <button
          type="button"
          class="light-button"
          :disabled="agentPage <= 1"
          @click="goAgentPage(agentPage - 1)"
        >
          上一页
        </button>
        <button
          v-for="page in agentPageButtons"
          :key="page"
          type="button"
          class="light-button"
          :class="{ active: page === agentPage }"
          @click="goAgentPage(page)"
        >
          {{ page }}
        </button>
        <button
          type="button"
          class="light-button"
          :disabled="agentPage >= totalAgentPages"
          @click="goAgentPage(agentPage + 1)"
        >
          下一页
        </button>
      </div>
    </nav>

    <div v-if="curlExampleOpen" class="agent-dialog-backdrop">
      <section
        class="agent-dialog agent-curl-dialog"
        role="dialog"
        aria-modal="true"
        aria-labelledby="agent-curl-title"
      >
        <header class="agent-curl-header">
          <div class="agent-curl-title-wrap">
            <span class="agent-curl-brand-mark" aria-hidden="true">API</span>
            <div>
              <p>已发布 Agent · API 调用</p>
              <h2 id="agent-curl-title">{{ curlExample?.agentName || "Agent API 对接说明" }}</h2>
            </div>
          </div>
          <button
            type="button"
            class="app-dialog-close"
            aria-label="关闭"
            title="关闭"
            :disabled="curlExampleLoading"
            @click="closeCurlExample"
            >×</button
          >
        </header>
        <div class="dialog-body agent-curl-body">
          <div v-if="curlExampleLoading" class="agent-curl-loading" role="status">
            <span></span><span></span><span></span>
            正在加载 Agent API 对接文档…
          </div>
          <article v-else-if="curlExample?.markdown" class="agent-api-guide" v-html="curlGuideHtml"></article>
          <p v-if="curlExampleError" class="agent-error">{{ curlExampleError }}</p>
        </div>
        <footer class="agent-curl-footer">
          <span>令牌仅在请求时使用，请勿提交到代码仓库</span>
          <button
            type="button"
            class="secondary-button"
            :disabled="curlExampleLoading"
            @click="closeCurlExample"
            >关闭</button
          >
          <button
            type="button"
            class="secondary-button"
            :disabled="curlExampleLoading || !curlExample?.markdown"
            @click="downloadCurlGuide"
          >下载对接文档 (.md)</button>
        </footer>
      </section>
    </div>

    <div
      v-if="deleteConfirmOpen"
      class="agent-recall-backdrop agent-delete-backdrop"
      @click.self="closeDeleteConfirm"
    >
      <section
        class="agent-recall-dialog agent-delete-dialog"
        role="alertdialog"
        aria-modal="true"
        aria-labelledby="agent-delete-title"
        aria-describedby="agent-delete-description"
      >
        <header class="agent-recall-header agent-delete-header">
          <span class="agent-recall-icon agent-delete-icon" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none">
              <path d="M4 7h16" />
              <path d="M9 7V4h6v3" />
              <path d="m7 7 1 13h8l1-13" />
              <path d="M10 11v5M14 11v5" />
            </svg>
          </span>
          <div>
            <p>Agent 管理</p>
            <h2 id="agent-delete-title">确认删除 Agent</h2>
          </div>
          <button
            type="button"
            class="agent-recall-close"
            aria-label="关闭"
            title="关闭"
            :disabled="saving"
            @click="closeDeleteConfirm"
            >×</button
          >
        </header>

        <div class="agent-recall-body agent-delete-body">
          <p id="agent-delete-description">
            确认永久删除
            <strong>「{{ deleteTarget?.name || deleteTarget?.id }}」</strong>？
          </p>
          <div class="agent-recall-note agent-delete-note">
            <span aria-hidden="true">!</span>
            <p>删除后该 Agent 的配置将无法恢复。如需保留，请先导出配置再执行删除。</p>
          </div>
          <p v-if="deleteConfirmError" class="agent-recall-error">{{ deleteConfirmError }}</p>
        </div>

        <footer class="agent-recall-actions">
          <button
            type="button"
            class="agent-recall-cancel"
            :disabled="saving"
            @click="closeDeleteConfirm"
          >
            取消
          </button>
          <button
            type="button"
            class="agent-delete-submit"
            :disabled="saving"
            @click="confirmDeleteAgent"
          >
            <span v-if="saving" class="agent-recall-spinner" aria-hidden="true"></span>
            {{ saving ? "正在删除" : "确认删除" }}
          </button>
        </footer>
      </section>
    </div>

    <div v-if="recallConfirmOpen" class="agent-recall-backdrop" @click.self="closeRecallConfirm">
      <section
        class="agent-recall-dialog"
        role="alertdialog"
        aria-modal="true"
        aria-labelledby="agent-recall-title"
        aria-describedby="agent-recall-description"
      >
        <header class="agent-recall-header">
          <span class="agent-recall-icon" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none">
              <path d="M4 7h11a5 5 0 0 1 0 10H9" />
              <path d="m8 4-4 3 4 3" />
            </svg>
          </span>
          <div>
            <p>能力市场</p>
            <h2 id="agent-recall-title">确认回收能力</h2>
          </div>
          <button
            type="button"
            class="agent-recall-close"
            aria-label="关闭"
            title="关闭"
            :disabled="saving"
            @click="closeRecallConfirm"
            >×</button
          >
        </header>

        <div class="agent-recall-body">
          <p id="agent-recall-description">
            确认从能力市场回收
            <strong>「{{ recallTarget?.name || recallTarget?.id }}」</strong>？
          </p>
          <div class="agent-recall-note">
            <span aria-hidden="true">i</span>
            <p>回收后该能力将从市场下架，但不会删除 Agent 配置；后续仍可重新发布。</p>
          </div>
          <p v-if="recallConfirmError" class="agent-recall-error">{{ recallConfirmError }}</p>
        </div>

        <footer class="agent-recall-actions">
          <button
            type="button"
            class="agent-recall-cancel"
            :disabled="saving"
            @click="closeRecallConfirm"
          >
            取消
          </button>
          <button
            type="button"
            class="agent-recall-submit"
            :disabled="saving"
            @click="confirmRecallAgent"
          >
            <span v-if="saving" class="agent-recall-spinner" aria-hidden="true"></span>
            {{ saving ? "正在回收" : "确认回收" }}
          </button>
        </footer>
      </section>
    </div>

    <div v-if="dialogOpen" class="agent-dialog-backdrop">
      <form class="agent-dialog" role="dialog" aria-modal="true" aria-labelledby="agent-settings-title" @submit.prevent="saveAgent">
        <header>
          <div>
            <p>{{ dialogMode === "create" ? "新增Agent" : "Agent设置" }}</p>
            <h2 id="agent-settings-title">{{ dialogMode === "create" ? "创建自研 Agent" : form.name || form.id }}</h2>
          </div>
          <button
            type="button"
            class="app-dialog-close"
            aria-label="关闭"
            title="关闭"
            :disabled="saving"
            @click="closeDialog"
            >×</button
          >
        </header>

        <div class="dialog-body">
          <label v-if="dialogMode === 'edit'">
            <span>Agent ID</span>
            <input :value="form.id" disabled />
          </label>
          <label>
            <span>Agent名称</span>
            <input v-model.trim="form.name" placeholder="行业研究助手" required />
          </label>
          <label>
            <span>运行模式</span>
            <select v-model="form.defaultMode">
              <option value="role_chat">角色问答（自主探索已授权资源）</option>
              <option value="agent_chat">工具智能体（MCP / API / SQL）</option>
            </select>
          </label>
          <label class="checkbox-row default-agent-row">
            <input v-model="form.defaultAgent" type="checkbox" />
            <span>设为默认Agent</span>
          </label>
          <label>
            <span>绑定模型</span>
            <select v-model="form.modelName" :disabled="models.length === 0">
              <option v-if="models.length === 0" value="">后端未返回可用模型</option>
              <option v-for="model in models" :key="model.value" :value="model.value">
                {{ model.label || model.value }}
              </option>
            </select>
          </label>
          <label v-if="form.defaultMode === 'agent_chat'" class="runtime-environment-field">
            <span>运行环境</span>
            <select v-model="form.workflowConfig.runtimeEnvironment">
              <option value="">未指定（跟随资产）</option>
              <option value="DEV">DEV</option>
              <option value="TEST">TEST</option>
              <option value="UAT">UAT</option>
              <option value="PROD">PROD</option>
            </select>
            <small>与 MCP 资产环境一致；设置后作为计划和工具执行的权威环境。</small>
          </label>
          <label>
            <span>标签</span>
            <input v-model="form.skillTags" placeholder="投研, 风控, 财报" />
          </label>
          <label class="wide-field">
            <span>业务描述</span>
            <textarea v-model.trim="form.description" rows="2"></textarea>
          </label>
          <label class="wide-field">
            <span>业务场景</span>
            <textarea v-model="form.usageScenarios" rows="3" placeholder="每行一个场景"></textarea>
          </label>
          <label class="wide-field">
            <span>系统提示词</span>
            <textarea v-model.trim="form.systemPrompt" rows="5"></textarea>
          </label>
          <label class="wide-field">
            <span>首次问候</span>
            <textarea v-model.trim="form.firstUseGreeting" rows="2"></textarea>
          </label>
          <label class="wide-field">
            <span>快捷问题</span>
            <textarea v-model="form.quickQuestions" rows="3" placeholder="每行一个问题"></textarea>
          </label>
          <section class="agent-resource-selector wide-field" aria-label="可查阅的资料">
            <div class="agent-resource-selector-copy">
              <strong>可查阅的资料</strong>
              <span>允许 Agent 查阅以下资料，查找依据、补充信息并引用来源。</span>
              <label v-for="resource in resourceOptions" :key="resource.id">
                <input v-model="form.resourceIds" type="checkbox" :value="resource.id" />
                {{ resource.id === "knowledge_documents" ? "从知识文档中查找答案" : resource.label }}
              </label>
              <span v-if="!resourceOptions.length">当前账号没有可分配的数据资源。</span>
              <div v-if="form.resourceIds.length" class="agent-resource-settings">
                <section
                  v-if="form.resourceIds.includes('knowledge_documents')"
                  class="agent-resource-selector agent-resource-documents"
                >
                  <div class="agent-resource-selector-copy">
                    <strong>可查阅的文档</strong>
                    <span>选择此 Agent 要查阅的制度、业务规则、需求说明或数据字典。</span>
                  </div>
                  <div class="agent-resource-selector-action">
                    <span :class="{ 'is-selected': selectedDocumentIds.length }">
                      {{ selectedDocumentIds.length ? `已选 ${selectedDocumentIds.length} 份` : "未选择文档" }}
                    </span>
                    <button type="button" class="agent-picker-text-button" @click="openDocumentPicker">
                      {{ selectedDocumentIds.length ? "调整文档" : "选择文档" }}
                      <span aria-hidden="true">›</span>
                    </button>
                  </div>
                </section>
                <label><span>何时查阅资料</span>
                  <select v-model="form.resourceSelectionStrategy">
                    <option value="task_driven">按问题需要自动查阅</option>
                    <option value="explicit_request">在对话中勾选使用资料后查阅</option>
                  </select>
                </label>
                <small>Agent 只能查阅使用者有权访问的内容。</small>
              </div>
            </div>
          </section>
          <section class="agent-resource-selector wide-field">
            <div class="agent-resource-selector-copy">
              <strong>Skills</strong>
              <span>选择当前账号已获授权且处于已发布状态的领域技能。</span>
            </div>
            <div class="agent-resource-selector-action">
              <span :class="{ 'is-selected': selectedDomainSkillIds.length }">
                {{
                  selectedDomainSkillIds.length
                    ? `已选 ${selectedDomainSkillIds.length} 个`
                    : "未选择 Skill"
                }}
              </span>
              <button type="button" class="agent-picker-text-button" @click="openSkillPicker">
                {{ selectedDomainSkillIds.length ? "调整 Skills" : "选择 Skills" }}
                <span aria-hidden="true">›</span>
              </button>
            </div>
          </section>
          <section
            v-if="form.defaultMode === 'agent_chat'"
            class="agent-resource-selector wide-field"
            aria-label="数据库资产绑定"
          >
            <div class="agent-resource-selector-copy">
              <strong>数据库资产绑定</strong>
              <span
                >仅支持绑定数据库资产；启用后，Agent
                的数据库检索与执行将固定使用该资产，不会切换到其他数据库。</span
              >
              <label>
                <input v-model="form.defaultDataAssetEnabled" type="checkbox" />
                启用数据库资产绑定
              </label>
              <div v-if="form.defaultDataAssetEnabled" class="agent-resource-settings">
                <label>
                  <span>数据库资产名称</span>
                  <input
                    v-model.trim="form.defaultDataAssetName"
                    placeholder="例如：客户经营分析数据库"
                  />
                </label>
              </div>
            </div>
          </section>
          <section
            v-if="form.defaultMode === 'agent_chat'"
            class="agent-resource-selector wide-field"
          >
            <div class="agent-resource-selector-copy">
              <strong>可用工具</strong>
              <span>按当前 Agent 的业务范围选择可调用工具。</span>
              <small v-if="selectedToolNames.length > selectedPublishedToolCount"
                >另有
                {{ selectedToolNames.length - selectedPublishedToolCount }}
                项既有调用设置，保存时保留，可在高级设置中查看。</small
              >
            </div>
            <div class="agent-resource-selector-action">
              <span :class="{ 'is-selected': selectedPublishedToolCount }">
                {{
                  selectedPublishedToolCount
                    ? `已选 ${selectedPublishedToolCount} 个工具`
                    : "未选择工具"
                }}
              </span>
              <button type="button" class="agent-picker-text-button" @click="openToolPicker">
                {{ selectedToolNames.length ? "调整选择" : "选择工具" }}
                <span aria-hidden="true">›</span>
              </button>
            </div>
          </section>

          <details
            v-if="form.defaultMode === 'agent_chat' && selectedToolNames.length"
            class="agent-workflow-builder wide-field"
          >
            <summary><span>工具调用规则</span><small>高级</small></summary>
            <div class="agent-tool-picker-head">
              <div>
                <strong>MCP 工具编排</strong>
                <span>按当前 Agent 的勾选工具配置执行顺序、依赖和确认节点</span>
              </div>
              <label class="workflow-enable">
                <input v-model="form.workflowConfig.enabled" type="checkbox" />
                <span>启用</span>
              </label>
            </div>
            <div v-if="isPlatformAdmin" class="workflow-budget-hint">
              智能决策可按任务使用更小预算，但不得超过以下 Agent 配置上限。
            </div>
            <div v-if="isPlatformAdmin" class="workflow-strategy">
              <label>
                <span>执行模式</span>
                <select v-model="form.workflowConfig.executionStrategy.mode">
                  <option value="sequential">顺序执行</option>
                  <option value="hybrid">混合执行</option>
                  <option value="parallel">并行优先</option>
                </select>
              </label>
              <label>
                <span>最大步骤（上限）</span>
                <input
                  v-model.number="form.workflowConfig.executionStrategy.maxSteps"
                  type="number"
                  min="1"
                  max="50"
                  step="1"
                />
              </label>
              <label>
                <span>成本预算上限（额度）</span>
                <input
                  v-model.number="form.workflowConfig.executionStrategy.costBudget"
                  type="number"
                  min="0"
                  max="1000000"
                  step="0.1"
                />
              </label>
              <label>
                <span>时延预算上限（毫秒）</span>
                <input
                  v-model.number="form.workflowConfig.executionStrategy.latencyBudgetMs"
                  type="number"
                  min="1000"
                  max="3600000"
                  step="1000"
                />
              </label>
              <label>
                <span>工具失败重试次数</span>
                <input
                  v-model.number="form.workflowConfig.executionStrategy.toolRetryAttempts"
                  type="number"
                  min="0"
                  max="5"
                />
              </label>
              <label class="checkbox-row">
                <input
                  v-model="form.workflowConfig.executionStrategy.stopOnError"
                  type="checkbox"
                />
                <span>失败后停止</span>
              </label>
              <label class="checkbox-row">
                <input
                  v-model="form.workflowConfig.executionStrategy.allowParallel"
                  type="checkbox"
                />
                <span>允许并行</span>
              </label>
            </div>
            <div class="workflow-step-list">
              <article
                v-for="(step, index) in workflowSteps"
                :key="step.tool"
                class="workflow-step-row"
              >
                <div class="workflow-step-order">
                  <strong>{{ index + 1 }}</strong>
                  <div>
                    <button
                      type="button"
                      :disabled="index === 0"
                      title="上移"
                      @click="moveWorkflowStep(index, -1)"
                      >↑</button
                    >
                    <button
                      type="button"
                      :disabled="index === workflowSteps.length - 1"
                      title="下移"
                      @click="moveWorkflowStep(index, 1)"
                      >↓</button
                    >
                  </div>
                </div>
                <div class="workflow-step-main">
                  <header>
                    <strong>{{ step.tool }}</strong>
                    <label>
                      <input v-model="step.required" type="checkbox" />
                      <span>必需</span>
                    </label>
                  </header>
                  <details class="workflow-tool-description">
                    <summary>工具说明</summary>
                    <textarea
                      :value="workflowToolDescription(step.tool)"
                      rows="2"
                      placeholder="说明模型何时调用、输入要求、输出如何使用"
                      @input="setWorkflowToolDescription(step.tool, $event.target.value)"
                    ></textarea>
                  </details>
                  <div class="workflow-step-controls">
                    <label>
                      <span>确认策略</span>
                      <select v-model="step.confirmation">
                        <option value="inherit_policy">继承策略</option>
                        <option value="auto_execute">自动执行</option>
                        <option value="ask_before_execute">执行前确认</option>
                        <option value="deny">禁止执行</option>
                      </select>
                    </label>
                    <label>
                      <span>条件表达式</span>
                      <input
                        v-model.trim="step.condition"
                        placeholder="例如 asset_total &gt; 1000000"
                      />
                    </label>
                  </div>
                  <div v-if="selectedToolNames.length > 1" class="workflow-dependencies">
                    <span>前置依赖</span>
                    <div class="workflow-dependency-picker">
                      <select
                        value=""
                        @change="
                          addWorkflowDependency(step, $event.target.value);
                          $event.target.value = '';
                        "
                      >
                        <option value="">选择前置依赖</option>
                        <option
                          v-for="toolName in availableWorkflowDependencies(step)"
                          :key="`${step.tool}-${toolName}`"
                          :value="toolName"
                        >
                          {{ toolName }}
                        </option>
                      </select>
                      <div
                        v-if="workflowStepDependencies(step).length"
                        class="workflow-dependency-tags"
                      >
                        <button
                          v-for="toolName in workflowStepDependencies(step)"
                          :key="`${step.tool}-${toolName}-dependency`"
                          type="button"
                          title="移除前置依赖"
                          @click="removeWorkflowDependency(step, toolName)"
                        >
                          <span>{{ toolName }}</span>
                          <strong>x</strong>
                        </button>
                      </div>
                    </div>
                  </div>
                </div>
              </article>
            </div>
          </details>

          <section class="agent-resource-selector wide-field">
            <div class="agent-resource-selector-copy">
              <strong>协作 Agent</strong>
              <span>可选。协作 Agent 仅接收委派的问题，不继承数据和工具权限。</span>
            </div>
            <div class="agent-resource-selector-action">
              <span :class="{ 'is-selected': form.workflowConfig.openCodeSubagentIds.length }">
                已选 {{ form.workflowConfig.openCodeSubagentIds.length }} / 12
              </span>
              <button type="button" class="agent-picker-text-button" aria-haspopup="dialog" @click="openDelegatePicker">
                {{ form.workflowConfig.openCodeSubagentIds.length ? "调整协作 Agent" : "选择协作 Agent" }}
                <span aria-hidden="true">›</span>
              </button>
            </div>
          </section>
          <section v-if="dialogMode === 'edit' && form.defaultMode === 'agent_chat'" class="routing-settings wide-field">
            <label class="checkbox-row">
              <input v-model="form.routingSettings.smartSelectionEnabled" type="checkbox" />
              <span>启用智能工具选择</span>
            </label>
            <label class="checkbox-row">
              <input v-model="form.routingSettings.limitParallelCalls" type="checkbox" />
              <span>限制并行调用</span>
            </label>
            <label>
              <span>最大并行数</span>
              <input
                v-model.number="form.routingSettings.maxParallelCalls"
                type="number"
                min="1"
                max="10"
              />
            </label>
            <label>
              <span>最大相关 MCP 工具数</span>
              <input
                v-model.number="form.routingSettings.maxRelevantMcpTools"
                type="number"
                min="1"
                max="20"
              />
            </label>
          </section>
        </div>

        <p v-if="dialogError" class="agent-error">{{ dialogError }}</p>

        <footer>
          <button type="button" class="secondary-button" :disabled="saving" @click="closeDialog"
            >取消</button
          >
          <button type="submit" class="primary-button" :disabled="saving">
            {{ saving ? "保存中" : "保存" }}
          </button>
        </footer>
      </form>

      <dialog ref="delegateDialog" class="agent-resource-dialog agent-delegate-dialog"
        aria-labelledby="delegate-title" @keydown.esc.stop>
        <header>
          <div>
            <h2 id="delegate-title">选择协作 Agent</h2>
            <span>仅可选择已发布且有权使用的 Agent，最多选择 12 个。</span>
          </div>
          <button type="button" class="app-dialog-close" aria-label="关闭协作选择" @click="$refs.delegateDialog.close()">×</button>
        </header>
        <div class="agent-resource-dialog-body">
          <div class="agent-skill-searchbar">
            <label>
              <span>搜索 Agent</span>
              <input v-model="delegateQuery" type="search" placeholder="搜索名称、分类或描述" autofocus />
            </label>
            <label>
              <span>业务分类</span>
              <select v-model="delegateCategory">
                <option value="">全部分类</option>
                <option v-for="tag in delegateCategories" :key="tag" :value="tag">{{ tag }}</option>
              </select>
            </label>
          </div>
          <p v-if="delegateLoading" role="status" class="agent-tool-empty">正在加载协作 Agent…</p>
          <div v-else-if="delegateError" role="alert" class="agent-tool-empty">
            {{ delegateError }}
            <button type="button" class="agent-picker-text-button" @click="loadDelegates">重新加载</button>
          </div>
          <template v-else>
            <div class="delegate-toolbar">
              <span role="status">共 {{ filteredDelegates.length }} 个</span>
              <label><input v-model="delegatesSelectedOnly" type="checkbox" />仅看已选</label>
            </div>
            <div v-if="filteredDelegates.length" class="delegate-results">
              <label v-for="item in filteredDelegates" :key="item.id" class="agent-document-check"
                :class="{ active: delegateDraft.includes(item.id) }">
                <input v-model="delegateDraft" type="checkbox" :value="item.id"
                  :disabled="delegateDraft.length >= 12 && !delegateDraft.includes(item.id)" />
                <span>
                  <strong>{{ item.name }}</strong>
                  <small>{{ item.unavailable ? "当前不可用，可取消绑定" : item.categories.join(" · ") }}</small>
                  <em v-if="item.description" :title="item.description">{{ item.description }}</em>
                </span>
              </label>
            </div>
            <p v-else class="agent-tool-empty">{{ delegateQuery || delegateCategory || delegatesSelectedOnly
              ? "没有匹配的 Agent，请调整筛选条件。" : "暂无可用的协作 Agent。" }}</p>
          </template>
        </div>
        <footer>
          <span aria-live="polite">已选 {{ delegateDraft.length }} / 12</span>
          <button type="button" class="secondary-button" @click="$refs.delegateDialog.close()">取消</button>
          <button type="button" class="primary-button" :disabled="delegateLoading || !!delegateError"
            @click="confirmDelegates">确认选择</button>
        </footer>
      </dialog>

      <div
        v-if="documentPickerOpen"
        class="agent-resource-dialog-backdrop"
        role="presentation"
        @click.self="closeDocumentPicker"
        @keydown.esc="closeDocumentPicker"
      >
        <section
          class="agent-resource-dialog"
          role="dialog"
          aria-modal="true"
          aria-labelledby="agent-document-picker-title"
        >
          <header>
            <div>
              <p>Agent 设置</p>
              <h2 id="agent-document-picker-title">选择知识文档</h2>
              <span>仅展示当前账号有权访问的文档；选择会在保存 Agent 后生效。</span>
            </div>
            <button
              type="button"
              class="app-dialog-close"
              aria-label="关闭文档选择"
              title="关闭"
              @click="closeDocumentPicker"
              >×</button
            >
          </header>

          <div class="agent-resource-dialog-body">
            <div v-if="normalizedKnowledgeDocuments.length" class="agent-document-searchbar">
              <label>
                <span>搜索已有文档</span>
                <input
                  v-model.trim="documentSearchQuery"
                  type="search"
                  placeholder="搜索文档名称、标签、来源或 ID"
                  autofocus
                />
              </label>
              <label>
                <span>业务分类</span>
                <select v-model="documentCategoryFilter">
                  <option
                    v-for="option in documentCategoryOptions"
                    :key="option.value"
                    :value="option.value"
                  >
                    {{ option.label }}
                  </option>
                </select>
              </label>
              <label>
                <span>文档类型</span>
                <select v-model="documentTypeFilter">
                  <option
                    v-for="option in documentTypeOptions"
                    :key="option.value"
                    :value="option.value"
                  >
                    {{ option.label }}
                  </option>
                </select>
              </label>
            </div>
            <div v-if="normalizedKnowledgeDocuments.length" class="agent-document-batchbar">
              <label class="agent-document-select-current">
                <input
                  type="checkbox"
                  :checked="documentPageFullySelected"
                  @change="toggleDocumentPage($event.target.checked)"
                />
                <span>选择本页</span>
              </label>
              <strong>{{ documentResultLabel }}</strong>
            </div>
            <div v-if="pagedDocuments.length" class="agent-document-checklist">
              <label
                v-for="document in pagedDocuments"
                :key="document.resourceKey"
                class="agent-document-check"
                :class="{
                  active: resourceSelected(document),
                  disabled: !documentSelectable(document),
                }"
                :title="document.title"
              >
                <input
                  type="checkbox"
                  :checked="resourceSelected(document)"
                  :disabled="!documentSelectable(document)"
                  @change="toggleDocument(document)"
                />
                <span>
                  <strong>{{ document.title }}</strong>
                  <small
                    >{{ document.category }} · {{ document.documentType }} ·
                    {{ documentStatusLabel(document.lifecycleStatus) }}</small
                  >
                  <em
                    >{{ document.source || document.fileName || document.docId }} ·
                    {{ documentUpdatedLabel(document) }}</em
                  >
                </span>
              </label>
            </div>
            <p v-else-if="normalizedKnowledgeDocuments.length" class="agent-tool-empty"
              >没有匹配的知识文档，请调整关键词或筛选条件。</p
            >
            <p v-else class="agent-tool-empty">暂无有权访问的知识文档。</p>
            <nav
              v-if="filteredDocuments.length"
              class="agent-resource-pagination"
              aria-label="知识文档分页"
            >
              <button
                type="button"
                :disabled="documentPickerPage <= 1"
                @click="changeDocumentPickerPage(documentPickerPage - 1)"
                >上一页</button
              >
              <span
                >第 {{ documentPickerPage }} / {{ documentPickerPageCount }} 页，共
                {{ filteredDocuments.length }} 份</span
              >
              <button
                type="button"
                :disabled="documentPickerPage >= documentPickerPageCount"
                @click="changeDocumentPickerPage(documentPickerPage + 1)"
                >下一页</button
              >
            </nav>
          </div>

          <footer>
            <button
              v-if="selectedDocumentIds.length"
              type="button"
              class="agent-resource-clear-button"
              @click="clearSelectedDocuments"
            >
              清空已选
            </button>
            <span v-else></span>
            <button type="button" class="primary-button" @click="closeDocumentPicker">
              完成（已选 {{ selectedDocumentIds.length }} 份）
            </button>
          </footer>
        </section>
      </div>

      <div
        v-if="skillPickerOpen"
        class="agent-resource-dialog-backdrop"
        role="presentation"
        @click.self="closeSkillPicker"
        @keydown.esc="closeSkillPicker"
      >
        <section
          class="agent-resource-dialog"
          role="dialog"
          aria-modal="true"
          aria-labelledby="agent-skill-picker-title"
        >
          <header>
            <div>
              <p>Agent 设置</p>
              <h2 id="agent-skill-picker-title">选择 Skills</h2>
              <span>仅展示权限设置允许访问的已发布 Skills；选择会在保存 Agent 后生效。</span>
            </div>
            <button
              type="button"
              class="app-dialog-close"
              aria-label="关闭 Skill 选择"
              title="关闭"
              @click="closeSkillPicker"
              >×</button
            >
          </header>

          <div class="agent-resource-dialog-body">
            <div v-if="normalizedDomainSkills.length" class="agent-skill-searchbar">
              <label>
                <span>搜索 Skills</span>
                <input
                  v-model.trim="skillSearchQuery"
                  type="search"
                  placeholder="搜索 Skill 名称、分类、说明或 ID"
                  autofocus
                />
              </label>
              <label>
                <span>技能分类</span>
                <select v-model="skillCategoryFilter">
                  <option
                    v-for="option in skillCategoryOptions"
                    :key="option.value"
                    :value="option.value"
                    >{{ option.label }}</option
                  >
                </select>
              </label>
            </div>
            <div v-if="normalizedDomainSkills.length" class="agent-document-batchbar">
              <label class="agent-document-select-current">
                <input
                  type="checkbox"
                  :checked="skillPageFullySelected"
                  @change="toggleSkillPage($event.target.checked)"
                />
                <span>选择本页</span>
              </label>
              <strong>{{ skillResultLabel }}</strong>
            </div>
            <div v-if="pagedDomainSkills.length" class="agent-document-checklist">
              <label
                v-for="skill in pagedDomainSkills"
                :key="skill.resourceKey"
                class="agent-document-check"
                :class="{ active: resourceSelected(skill) }"
                :title="skill.title"
              >
                <input
                  type="checkbox"
                  :checked="resourceSelected(skill)"
                  @change="toggleDocument(skill)"
                />
                <span>
                  <strong>{{ skill.title }}</strong>
                  <small>{{ skill.category }} · 已发布</small>
                  <em>{{ skill.description || skill.docId }}</em>
                </span>
              </label>
            </div>
            <p v-else-if="normalizedDomainSkills.length" class="agent-tool-empty"
              >没有匹配的 Skill，请调整关键词或分类。</p
            >
            <p v-else class="agent-tool-empty">暂无有权访问的已发布 Skill。</p>
            <nav
              v-if="filteredDomainSkills.length"
              class="agent-resource-pagination"
              aria-label="Skills 分页"
            >
              <button
                type="button"
                :disabled="skillPickerPage <= 1"
                @click="changeSkillPickerPage(skillPickerPage - 1)"
                >上一页</button
              >
              <span
                >第 {{ skillPickerPage }} / {{ skillPickerPageCount }} 页，共
                {{ filteredDomainSkills.length }} 个</span
              >
              <button
                type="button"
                :disabled="skillPickerPage >= skillPickerPageCount"
                @click="changeSkillPickerPage(skillPickerPage + 1)"
                >下一页</button
              >
            </nav>
          </div>

          <footer>
            <button
              v-if="selectedDomainSkillIds.length"
              type="button"
              class="agent-resource-clear-button"
              @click="clearSelectedSkills"
              >清空已选</button
            >
            <span v-else></span>
            <button type="button" class="primary-button" @click="closeSkillPicker"
              >完成（已选 {{ selectedDomainSkillIds.length }} 个）</button
            >
          </footer>
        </section>
      </div>
    </div>

    <div
      v-if="toolPickerOpen"
      class="agent-resource-dialog-backdrop"
      role="presentation"
      @click.self="closeToolPicker"
      @keydown.esc="closeToolPicker"
    >
      <section
        class="agent-resource-dialog agent-tool-selection-dialog"
        role="dialog"
        aria-modal="true"
        aria-labelledby="agent-tool-picker-title"
      >
        <header>
          <div>
            <p>Agent 设置</p>
            <h2 id="agent-tool-picker-title">选择工具</h2>
            <span>选择有权使用的系统基础工具和已发布业务工具，勾选后即可供 Agent 使用。</span>
          </div>
          <button
            type="button"
            class="app-dialog-close"
            aria-label="关闭工具选择"
            title="关闭"
            @click="closeToolPicker"
            >×</button
          >
        </header>

        <div class="agent-resource-dialog-body">
          <div v-if="registeredMcpTools.length" class="agent-tool-searchbar">
            <label>
              <span>搜索工具</span>
              <input
                v-model.trim="toolSearchQuery"
                type="search"
                placeholder="搜索工具名称或用途"
                autofocus
              />
            </label>
            <label>
              <span>业务分类</span>
              <select v-model="toolBusinessCategoryFilter">
                <option
                  v-for="option in mcpBusinessCategoryOptions"
                  :key="option.value"
                  :value="option.value"
                >
                  {{ option.label }}
                </option>
              </select>
            </label>
            <strong>{{ mcpToolGroupSummary }}</strong>
          </div>
          <div
            v-if="registeredMcpTools.length && filteredMcpTools.length"
            class="agent-tool-group-list"
          >
            <section v-for="group in mcpToolGroups" :key="group.key" class="agent-tool-group">
              <header>
                <div>
                  <strong>{{ group.label }}</strong>
                  <span
                    >{{ group.selectedCount }} / {{ group.tools.length }} 已选 ·
                    {{ group.subtitle }}</span
                  >
                </div>
                <button
                  type="button"
                  class="secondary-button compact-button"
                  @click="toggleToolGroup(group)"
                >
                  {{ isToolGroupFullySelected(group) ? "取消本组" : "选择本组" }}
                </button>
              </header>
              <div class="agent-tool-checklist">
                <label
                  v-for="tool in group.tools"
                  :key="tool.localToolName"
                  class="agent-tool-check"
                  :class="{ active: pickerSelectedToolNames.includes(tool.localToolName) }"
                  :title="tool.description"
                >
                  <input
                    type="checkbox"
                    :checked="pickerSelectedToolNames.includes(tool.localToolName)"
                    @change="toggleTool(tool.localToolName)"
                  />
                  <span>
                    <strong>{{
                      tool.chineseAlias ||
                      tool.displayName ||
                      tool.remoteToolName ||
                      tool.localToolName
                    }}</strong>
                    <small>
                      {{ tool.description || "在授权范围内查询已选模板" }}
                    </small>
                    <small v-if="tool.applicabilitySummary" class="agent-tool-applicability">
                      适用范围：{{ tool.applicabilitySummary }}
                    </small>
                  </span>
                </label>
              </div>
            </section>
          </div>
          <p v-else-if="registeredMcpTools.length" class="agent-tool-empty"
            >没有匹配的 MCP 工具，请调整关键词或筛选条件。</p
          >
          <p v-else class="agent-tool-empty"
            >暂无可选工具，请先在“MCP 工具发布”中完成发布并分配使用权限。</p
          >
        </div>

        <footer>
          <button
            v-if="selectedPublishedToolCount"
            type="button"
            class="agent-resource-clear-button"
            @click="clearSelectedTools"
          >
            清空已选
          </button>
          <span v-else></span>
          <button type="button" class="primary-button" @click="closeToolPicker">
            完成（已选 {{ selectedPublishedToolCount }} 个）
          </button>
        </footer>
      </section>
    </div>

    <div v-if="importDialogOpen" class="agent-dialog-backdrop">
      <form class="agent-dialog agent-import-dialog" @submit.prevent="importAgents">
        <header>
          <div>
            <p>批量导入</p>
            <h2>导入 Agent 配置</h2>
          </div>
          <button
            type="button"
            class="app-dialog-close"
            aria-label="关闭"
            title="关闭"
            :disabled="importing"
            @click="closeImportDialog"
            >×</button
          >
        </header>

        <div class="dialog-body agent-import-body">
          <section class="wide-field agent-import-tools">
            <label class="agent-file-button">
              <input type="file" accept=".json,.csv,.tsv,.xlsx,.xls" @change="handleImportFile" />
              <span>{{ importFileName || "选择 JSON / 表格文件" }}</span>
            </label>
            <button
              type="button"
              class="secondary-button"
              :disabled="!importText.trim()"
              @click="refreshImportPreview"
            >
              解析预览
            </button>
            <label class="checkbox-row">
              <input v-model="importOverwriteExisting" type="checkbox" />
              <span>覆盖已有自定义 Agent</span>
            </label>
          </section>

          <label class="wide-field">
            <span>粘贴 JSON、CSV 或 TSV 内容</span>
            <textarea
              v-model="importText"
              rows="9"
              placeholder="支持 agentId/id、agentName/name、model/modelName、tags、businessScenarios、quickQuestions 等字段别名"
            ></textarea>
          </label>

          <section class="wide-field agent-import-preview">
            <div class="agent-tool-picker-head">
              <div>
                <strong>导入预览</strong>
                <span>{{ importPreviewLabel }}</span>
              </div>
              <strong v-if="importItems.length">{{ importItems.length }} 个</strong>
            </div>
            <div v-if="importItems.length" class="agent-import-list">
              <article v-for="agent in previewList(importItems, 8)" :key="agent.id">
                <strong>{{ agent.name }}</strong>
                <span>{{ agent.id }}</span>
                <em>{{ agent.skillTags.join(" / ") || "未设置标签" }}</em>
              </article>
            </div>
            <p v-if="importItems.length > 8" class="agent-tool-empty"
              >仅展示前 8 个，确认导入时会处理全部 Agent。</p
            >
          </section>

          <section v-if="importResults.length" class="wide-field agent-import-results">
            <strong>导入结果</strong>
            <div>
              <span
                v-for="result in importResults"
                :key="`${result.id}-${result.status}`"
                :class="`is-${result.outcome || 'success'}`"
              >
                {{ result.name || result.id }}：{{ result.status }}
              </span>
            </div>
          </section>
        </div>

        <p v-if="importError" class="agent-error">{{ importError }}</p>

        <footer>
          <button
            type="button"
            class="secondary-button"
            :disabled="importing"
            @click="closeImportDialog"
            >关闭</button
          >
          <button
            type="submit"
            class="primary-button"
            :disabled="importing || importItems.length === 0"
          >
            {{ importing ? "导入中" : "确认导入" }}
          </button>
        </footer>
      </form>
    </div>

    <div v-if="importNotice.open" class="agent-dialog-backdrop agent-import-notice-backdrop">
      <section
        class="agent-import-notice"
        role="dialog"
        aria-modal="true"
        aria-labelledby="agent-import-notice-title"
      >
        <header>
          <div>
            <p>批量导入提示</p>
            <h2 id="agent-import-notice-title">{{ importNotice.title }}</h2>
          </div>
          <button
            type="button"
            class="app-dialog-close"
            aria-label="关闭"
            title="关闭"
            @click="closeImportNotice"
            >×</button
          >
        </header>
        <div class="agent-import-notice-body" :class="`is-${importNotice.tone}`">
          <span class="agent-import-notice-icon" aria-hidden="true">
            {{
              importNotice.tone === "success" ? "✓" : importNotice.tone === "warning" ? "!" : "×"
            }}
          </span>
          <div>
            <strong>{{ importNotice.message }}</strong>
            <ul v-if="importNotice.details.length">
              <li v-for="(detail, index) in importNotice.details" :key="`${index}-${detail}`">{{
                detail
              }}</li>
            </ul>
          </div>
        </div>
        <footer>
          <button type="button" class="primary-button" @click="closeImportNotice">知道了</button>
        </footer>
      </section>
    </div>
  </section>
</template>

<script src="../js/views/AgentWorkshopView.js"></script>
