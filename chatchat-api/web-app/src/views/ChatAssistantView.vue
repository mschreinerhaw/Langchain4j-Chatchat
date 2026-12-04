<template>
  <div class="chat-view">
    <section
      v-if="!historyDetailsLoading && selectedConversation?.missingMessageCount"
      class="history-detail-state history-detail-error"
      role="alert"
    >
      <strong>部分历史消息尚未恢复</strong>
      <p
        >有
        {{ selectedConversation.missingMessageCount }}
        条消息正文暂不可用，以下保留已恢复的内容。可再次点击左侧会话重试。</p
      >
    </section>
    <section v-if="historyDetailsLoading" class="history-detail-state" aria-live="polite">
      <span class="history-detail-spinner" aria-hidden="true"></span>
      <strong>正在加载历史会话</strong>
      <p>正在读取会话消息，请稍候。</p>
    </section>

    <section
      v-else-if="historyDetailError"
      class="history-detail-state history-detail-error"
      role="alert"
    >
      <strong>历史会话加载失败</strong>
      <p>{{ historyDetailError }}。可以再次点击左侧会话重试。</p>
    </section>

    <section
      v-else-if="!hasConversation && !selectedConversation?.missingMessageCount"
      class="hero-panel"
    >
      <slot name="welcome">
      <div
        class="hero-demo"
        role="img"
        :aria-label="`${heroTitle}能力协同演示：从业务请求到可信结果`"
      >
        <div class="hero-demo-glow" aria-hidden="true"></div>
        <div class="hero-demo-stage">
          <article class="hero-demo-card hero-request-card">
            <div class="hero-demo-card-label">
              <i></i>
              <span>业务请求</span>
            </div>
            <strong>{{ heroDemoPrompt }}</strong>
            <div class="hero-request-lines" aria-hidden="true">
              <span></span>
              <span></span>
              <span></span>
            </div>
          </article>

          <div class="hero-flow hero-flow-in" aria-hidden="true"> <i></i><i></i><i></i> </div>

          <div class="hero-assistant-core">
            <span class="hero-core-ring hero-core-ring-outer" aria-hidden="true"></span>
            <span class="hero-core-ring hero-core-ring-inner" aria-hidden="true"></span>
            <div class="hero-core-mark" :title="heroTitle">
              <span>{{ heroCoreName }}</span>
            </div>
            <small>正在为你处理</small>
          </div>

          <div class="hero-flow hero-flow-out" aria-hidden="true"> <i></i><i></i><i></i> </div>

          <article class="hero-demo-card hero-result-card">
            <div class="hero-demo-card-label">
              <i></i>
              <span>可信结果</span>
              <em>LIVE</em>
            </div>
            <div class="hero-result-steps">
              <div
                v-for="(step, index) in heroDemoSteps"
                :key="`${step}-${index}`"
                class="hero-result-step"
                :style="{ '--step-index': index }"
              >
                <span>{{ index + 1 }}</span>
                <strong>{{ step }}</strong>
                <i aria-hidden="true">✓</i>
              </div>
            </div>
          </article>
        </div>

        <div class="hero-capability-track">
          <span
            v-for="(capability, index) in heroDemoCapabilities"
            :key="`${capability}-${index}`"
            :style="{ '--capability-index': index }"
          >
            <i></i>{{ capability }}
          </span>
        </div>
      </div>
      <h1>{{ heroTitle }}</h1>
      <p>{{ heroIntro }}</p>
      <div v-if="displayAgentResponsibilities.length" class="hero-agent-scope">
        <span>职责</span>
        <strong v-for="item in displayAgentResponsibilities" :key="item" :title="item">{{
          item
        }}</strong>
      </div>
      </slot>
    </section>

    <ChatMessageList
      :business-canvas="businessMode"
      v-if="!historyDetailsLoading && !historyDetailError && hasConversation"
      ref="messageList"
      :messages="messages"
      :conversation-id="conversationId"
      :workspace-context="workspaceContext"
      :loading="loading"
      :allow-message-delete="!!conversationId && !loading"
      :user-id="userId"
      :active-agent="selectedAgent"
      @feedback="handleMessageFeedback"
      @stage-review="handleStageReview"
      @interaction-response="handleInteractionResponse"
      @delete-message="deleteMessage"
      @visualization-drill-down="handleVisualizationDrillDown"
      @visualization-preference="handleVisualizationPreference"
    />
    <p v-if="statusNotice" class="chat-status-notice">{{ statusNotice }}</p>
    <p v-if="uploadNotice" class="chat-status-notice">{{ uploadNotice }}</p>
    <div v-if="errorMessage" class="chat-error" role="alert">{{ userFacingErrorMessage }}
      <details v-if="userFacingErrorMessage !== errorMessage"><summary>查看技术原因</summary><pre>{{ errorMessage }}</pre></details>
    </div>

    <div v-if="pendingMcpConfirmation" class="mcp-confirm-backdrop">
      <section
        class="mcp-confirm-dialog"
        role="dialog"
        aria-modal="true"
        aria-label="MCP tool confirmation"
      >
        <header>
          <div>
            <p>MCP Policy Check</p>
            <h2>Confirm tool execution</h2>
          </div>
          <button
            type="button"
            class="dialog-close"
            :disabled="loading"
            title="拒绝并结束任务"
            @click="denyMcpConfirmation"
            >x</button
          >
        </header>
        <p class="mcp-confirm-timeout">
          该操作需要确认。确认期间任务保持等待状态，剩余 {{ pendingMcpCountdownText }}
        </p>
        <dl>
          <div>
            <dt>Purpose</dt>
            <dd>{{ pendingMcpConfirmation.purpose || "Tool execution requested by agent" }}</dd>
          </div>
          <div>
            <dt>Tool</dt>
            <dd>{{ pendingMcpConfirmation.displayName || pendingMcpConfirmation.toolName }}</dd>
          </div>
          <div>
            <dt>Risk</dt>
            <dd>{{ pendingMcpConfirmation.riskLevel || "unknown" }}</dd>
          </div>
          <div>
            <dt>Data scope</dt>
            <dd>{{ pendingMcpConfirmation.dataScope || "unknown" }}</dd>
          </div>
          <div>
            <dt>Action</dt>
            <dd>{{ pendingMcpConfirmation.operationType || "read" }}</dd>
          </div>
        </dl>
        <pre>{{ formatConfirmationParameters(pendingMcpConfirmation.parameters) }}</pre>
        <label>
          <span>After confirmation</span>
          <select v-model="confirmationRemember">
            <option value="">Allow once</option>
            <option value="tool_auto_execute">Always allow this tool</option>
            <option value="tool_always_confirm">Always confirm this tool</option>
            <option value="tool_deny">Deny this tool</option>
          </select>
        </label>
        <footer>
          <button
            type="button"
            class="secondary-button"
            :disabled="loading"
            @click="denyMcpConfirmation"
            >取消任务</button
          >
          <button
            type="button"
            class="danger-button"
            :disabled="loading"
            @click="denyMcpConfirmation"
            >Deny</button
          >
          <button
            type="button"
            class="primary-button"
            :disabled="loading"
            @click="confirmMcpExecution"
            >Confirm</button
          >
        </footer>
      </section>
    </div>

    <div class="chat-input-dock">
      <PromptComposer
        show-idea :idea-provider="suggestChatIdeas" :idea-context="chatIdeaContext" :max-length="200000"
        :simple-tools="businessMode" :allow-file-picker="businessMode"
        :business-references-enabled="businessMode"
        :placeholder="businessMode ? '输入问题，或上传资料' : undefined"
        :workspace-context="workspaceContext"
        ref="promptComposer"
        :conversation-key="[composerGeneration, tenantId, userId].join(':')"
        v-model="question"
        v-model:selected-agent-id="selectedAgentId"
        :agents="agents"
        :agents-loading="agentsLoading"
        :default-model-name="defaultModelName"
        :reasoning-efforts="codingModelOptions.find(model => model.value === (selectedAgent?.modelName || defaultModelName))?.reasoningEfforts || []"
        :suggestions="activeSuggestions"
        :loading="composerBusy"
        :running-visual-report="activeRunContext?.reportMode === 'visual'"
        :attachments="composerAttachments"
        :stop-available="canKillActiveRun"
        :show-suggestions="!businessMode && !hasConversation && activeSuggestions.length > 0"
        @pick="question = $event"
        @send="handleSend"
        @stop="killActiveRun"
        @clear="clearChat"
        @files="handleComposerFiles"
        @retry-file="retryComposerFile"
        @remove-file="removeComposerFile"
      >
        <template #collaboration-mode>
          <select v-model="collaborationMode" class="chat-collaboration-mode" aria-label="协作模式" :disabled="composerBusy">
            <option value="AUTOMATIC">自动执行</option>
            <option value="SMART">智能协作</option>
            <option value="STEP_BY_STEP">逐步确认</option>
          </select>
        </template>
      </PromptComposer>

      <div v-if="contextImageAnalyses.length" class="image-context-bar">
        <span>图片上下文</span>
        <button
          v-for="item in contextImageAnalyses"
          :key="item.id"
          type="button"
          class="image-context-chip"
          @click="removeImageContext(item.id)"
        >
          {{ formatImageType(item.imageType) }} · {{ formatConfidence(item.confidence) }} ×
        </button>
      </div>

      <div v-if="uploadDialogOpen" class="chat-upload-backdrop">
        <form class="chat-upload-dialog" @submit.prevent="uploadChatDocument">
          <header>
            <div>
              <p>文档上传</p>
              <h2>上传到文档库</h2>
            </div>
            <button
              type="button"
              class="app-dialog-close"
              aria-label="关闭"
              title="关闭"
              :disabled="uploadingDocument"
              @click="closeUploadDialog"
              >×</button
            >
          </header>

          <div class="chat-file-picker">
            <input
              ref="chatUploadFile"
              type="file"
              multiple
              accept=".txt,.md,.sql,.csv,.pdf,.doc,.docx,.xls,.xlsx"
              @change="handleUploadFileChange"
            />
            <button type="button" class="file-picker-button" @click="triggerUploadFilePicker"
              >选择文件</button
            >
            <span>{{
              uploadForm.files?.length > 1
                ? `${uploadForm.files.length} 个文件`
                : uploadForm.file?.name || "未选择文件，单文件最大 55MB"
            }}</span>
          </div>
          <p class="chat-upload-size-tip"
            >超过 5MB 的文档仅支持单文件上传，后台将按 5MB 分片处理后建立索引。</p
          >

          <input
            v-if="(uploadForm.files?.length || 0) <= 1"
            v-model="uploadForm.title"
            placeholder="文档标题"
          />
          <input v-model="uploadForm.source" placeholder="文档来源" />
          <section class="upload-category-field">
            <div class="upload-category-mode" aria-label="分类方式">
              <button
                type="button"
                :class="{ active: uploadForm.categoryMode === 'existing' }"
                :disabled="uploadingDocument || uploadCategoryOptions.length === 0"
                @click="uploadForm.categoryMode = 'existing'"
              >
                已有分类
              </button>
              <button
                type="button"
                :class="{ active: uploadForm.categoryMode === 'custom' }"
                :disabled="uploadingDocument"
                @click="uploadForm.categoryMode = 'custom'"
              >
                新建分类
              </button>
            </div>
            <select
              v-if="uploadForm.categoryMode === 'existing'"
              v-model="uploadForm.category"
              required
              :disabled="uploadingDocument || uploadCategoriesLoading"
            >
              <option value="" disabled>{{
                uploadCategoriesLoading ? "正在加载分类" : "选择已有分类"
              }}</option>
              <option
                v-for="category in uploadCategoryOptions"
                :key="category.name"
                :value="category.name"
              >
                {{ category.name }}
              </option>
            </select>
            <input
              v-else
              v-model.trim="uploadForm.newCategory"
              required
              placeholder="输入新分类名称"
            />
          </section>
          <input v-model="uploadForm.date" type="date" />
          <select v-model="uploadForm.documentType">
            <option v-for="option in documentTypeOptions" :key="option.value" :value="option.value">
              {{ option.label }}
            </option>
          </select>
          <input v-model="uploadForm.tags" placeholder="标签，多个用逗号分隔" />

          <label class="chat-upload-agent-toggle" :class="{ disabled: !selectedAgentId }">
            <input
              v-model="uploadForm.enableForAgent"
              type="checkbox"
              :disabled="!selectedAgentId"
            />
            <span>{{ selectedAgentId ? "启用到当前 Agent" : "选择 Agent 后可自动启用" }}</span>
          </label>

          <p v-if="uploadError" class="chat-error">{{ uploadError }}</p>
          <p v-if="uploadNotice" class="chat-upload-notice">{{ uploadNotice }}</p>

          <footer>
            <button
              v-if="uploadingDocument"
              type="button"
              class="secondary-button"
              @click="terminateDocumentUpload"
              >终止上传</button
            >
            <button type="submit" class="primary-button" :disabled="uploadingDocument">
              {{ uploadingDocument ? "上传中" : "上传文档" }}
            </button>
          </footer>
        </form>
      </div>

      <div v-if="imageDialogOpen" class="chat-upload-backdrop">
        <form
          class="chat-upload-dialog image-understanding-dialog"
          @submit.prevent="uploadAndAnalyzeImage"
        >
          <header>
            <div>
              <p>多模态输入</p>
              <h2>使用当前模型分析图片</h2>
            </div>
            <button
              type="button"
              class="app-dialog-close"
              aria-label="关闭"
              title="关闭"
              :disabled="uploadingImage"
              @click="closeImageDialog"
              >×</button
            >
          </header>

          <div class="chat-file-picker">
            <input
              ref="chatImageFile"
              type="file"
              accept="image/png,image/jpeg,image/webp,image/gif"
              @change="handleImageFileChange"
            />
            <button
              type="button"
              class="file-picker-button"
              :disabled="uploadingImage"
              @click="triggerImageFilePicker"
              >选择图片</button
            >
            <span>{{ imageForm.file?.name || "未选择图片，最大 10MB" }}</span>
          </div>

          <select v-model="imageForm.mode" :disabled="uploadingImage">
            <option v-for="option in imageModeOptions" :key="option.value" :value="option.value">
              {{ option.label }}
            </option>
          </select>
          <textarea
            v-model="imageForm.question"
            rows="3"
            :disabled="uploadingImage"
            placeholder="可选：你希望 Agent 重点看什么？"
          ></textarea>

          <section v-if="pendingImageAnalysis" class="image-analysis-preview">
            <div class="image-analysis-summary">
              <strong>{{ formatImageType(pendingImageAnalysis.imageType) }}</strong>
              <span
                >{{ formatImageAnalysisSource(pendingImageAnalysis.analysisSource) }} · 置信度
                {{ formatConfidence(pendingImageAnalysis.confidence) }}</span
              >
            </div>
            <p>{{ pendingImageAnalysis.summary }}</p>
            <pre>{{ pendingImageAnalysis.extractedText }}</pre>
          </section>

          <p v-if="imageUploadError" class="chat-error">{{ imageUploadError }}</p>

          <footer>
            <button
              type="button"
              class="secondary-button"
              :disabled="uploadingImage"
              @click="closeImageDialog"
              >取消</button
            >
            <button
              v-if="pendingImageAnalysis"
              type="button"
              class="primary-button"
              :disabled="uploadingImage"
              @click="confirmImageContext"
            >
              加入上下文
            </button>
            <button v-else type="submit" class="primary-button" :disabled="uploadingImage">
              {{ uploadingImage ? "分析中" : "上传并分析" }}
            </button>
          </footer>
        </form>
      </div>

      <Teleport to="body">
        <div
          v-if="deleteMessageCandidate"
          class="conversation-delete-backdrop"
          role="presentation"
          @mousedown.self="closeDeleteMessageDialog"
        >
          <section
            class="conversation-delete-dialog"
            role="alertdialog"
            aria-modal="true"
            aria-labelledby="message-delete-title"
            aria-describedby="message-delete-description"
            @keydown.esc="closeDeleteMessageDialog"
          >
            <div class="conversation-delete-icon" aria-hidden="true">
              <Trash2 :size="22" stroke-width="2" />
            </div>
            <div class="conversation-delete-copy">
              <h2 id="message-delete-title">删除回答</h2>
              <p id="message-delete-description">确定删除这条回答吗？</p>
              <strong>{{ String(deleteMessageCandidate.content || "这条回答") }}</strong>
              <small>删除后无法恢复。</small>
            </div>
            <footer class="conversation-delete-actions">
              <button
                ref="deleteMessageCancel"
                type="button"
                class="conversation-delete-cancel"
                :disabled="deleteMessagePending"
                @click="closeDeleteMessageDialog"
                >取消</button
              >
              <button
                type="button"
                class="conversation-delete-confirm"
                :disabled="deleteMessagePending"
                @click="confirmDeleteMessage"
              >
                <Trash2 :size="15" stroke-width="2" />
                {{ deleteMessagePending ? "删除中…" : "确认删除" }}
              </button>
            </footer>
          </section>
        </div>
      </Teleport>

      <p class="risk-note">内容由AI生成，仅供参考，不构成投资建议。市场有风险，投资需谨慎。</p>
    </div>
  </div>
</template>

<script src="../js/views/ChatAssistantView.js"></script>
