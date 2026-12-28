<template>
  <section class="message-panel" aria-live="polite">
    <ReportFiles v-if="conversationFiles.length" :key="conversationId" :files="conversationFiles"
      :allowed="pdfExportAllowed" :workspace-context="workspaceContext"
      @download="openArchivedResult($event.message, $event)" />
    <KnowledgeCitationDialog v-if="knowledgeCitation" :citation-id="knowledgeCitation" @close="knowledgeCitation = ''" />
    <article
      v-for="message in messages"
      :key="message.id"
      class="chat-message"
      :class="[
        message.role,
        {
          streaming: message.streaming,
          executing: isExecutionRunning(message),
          'streaming-has-content': message.streaming && message.content,
          'has-html-report': !message.streaming && !!messageVisualReport(message)?.htmlReport,
        },
      ]"
    >
      <div
        class="message-avatar"
        :title="message.role === 'user' ? displayUserId : assistantName(message)"
        :aria-label="message.role === 'user' ? displayUserId : assistantName(message)"
        >{{ message.role === "user" ? userAvatarLabel : runtimeAvatarLabel(message) }}</div
      >
      <div class="message-bubble" :class="{ 'business-result-canvas': businessCanvas && message.role === 'assistant' }">
        <div class="message-meta">
          <strong>{{ message.role === "user" ? displayUserId : assistantName(message) }}</strong>
          <div class="message-actions">
            <time>{{ formatTime(message.timestamp) }}</time>
            <button
              v-if="messageHasRenderableContent(message)"
              type="button"
              class="message-copy-button"
              :data-copied="copiedMessageId === message.id ? 'true' : undefined"
              :title="copiedMessageId === message.id ? 'Copied' : 'Copy answer'"
              :aria-label="copiedMessageId === message.id ? 'Copied answer' : 'Copy answer content'"
              @click="copyMessage(message)"
            >
              <Check v-if="copiedMessageId === message.id" :size="14" stroke-width="2.4" />
              <Copy v-else :size="14" stroke-width="2.2" />
            </button>
            <button
              v-if="allowMessageDelete && message.role === 'assistant' && !message.streaming"
              type="button"
              class="message-delete-button"
              title="删除这条回答"
              aria-label="删除这条回答"
              @click="$emit('delete-message', message)"
            >
              <Trash2 :size="14" stroke-width="2.2" />
            </button>
          </div>
        </div>
        <div class="message-delivery">
        <ChatAttachmentCards v-if="messageAttachments(message).length" :files="messageAttachments(message)"
          :workspace-context="workspaceContext" />
        <section v-if="message.role === 'assistant' && (stageActivityTargets.has(message.id) || stageReplayTargets.has(message.id))"
          class="chat-stage-results" aria-label="执行动态与阶段成果">
          <article v-for="stage in conversationStages(message)" :key="`${stage.attemptId}:${stage.stage}`" class="chat-stage-result">
            <header class="chat-stage-event">
              <h4>{{ stage.title }}</h4>
              <time v-if="stage.occurredAt">{{ formatTime(stage.occurredAt) }}</time>
              <span v-if="stage.elapsed && !stage.latestActivity && !(stage.activityRunning && stage.stage === 'EXPLORE')" class="chat-stage-elapsed" role="timer"
                aria-label="步骤耗时">{{ stage.elapsed }}</span>
            </header>
            <div v-if="stage.understandingThinking" class="chat-stage-thinking" role="status">
              <span class="workbench-spinner" aria-hidden="true"></span>
              模型正在思考…
            </div>
            <div v-else-if="stage.stage === 'EXPLORE' && stage.activityRunning && !stage.latestActivity"
              class="chat-stage-thinking" role="status">
              <span class="workbench-spinner" aria-hidden="true"></span>
              正在获取授权数据…
              <span v-if="stage.elapsed" class="chat-stage-elapsed" role="timer" aria-label="步骤耗时">{{ stage.elapsed }}</span>
            </div>
            <details v-if="stage.latestActivity" class="chat-stage-activity-details">
              <summary :aria-label="`${stage.title}执行动态：${stage.latestActivity.title}`">
                <span class="chat-stage-activity-icon" role="img" :aria-label="stage.activityRunning ? '进行中' : stage.latestActivity.statusLabel">
                  <span v-if="stage.activityRunning && !stage.understandingThinking" class="workbench-spinner" aria-hidden="true"></span>
                  <Check v-else-if="stage.latestActivity.state === 'done'" :size="14" :stroke-width="2.5" class="chat-stage-activity-check" aria-hidden="true" />
                  <span v-else class="chat-stage-activity-dot" aria-hidden="true"></span>
                </span>
                <span class="chat-stage-activity-latest" aria-live="polite" :title="stage.latestActivity.title">{{ stage.latestActivity.title }}</span>
                <ChevronRight :size="14" class="chat-stage-activity-chevron" aria-hidden="true" />
                <span v-if="stage.elapsed" class="chat-stage-elapsed" role="timer"
                  aria-label="步骤耗时">{{ stage.elapsed }}</span>
              </summary>
              <div class="chat-stage-activity-history" role="log" :aria-label="`${stage.title}事件记录`">
                  <div v-for="activity in stage.rows" :key="activity.id" class="chat-stage-activity"
                    :class="activity.state" :role="activity.critical ? 'alert' : undefined">
                    <span class="chat-stage-activity-icon" role="img" :aria-label="activity.statusLabel">
                      <Check v-if="activity.state === 'done'" :size="14" :stroke-width="2.5" class="chat-stage-activity-check" aria-hidden="true" />
                      <span v-else-if="stage.activityRunning && ['active', 'waiting', 'retrying'].includes(activity.state)"
                        class="workbench-spinner" aria-hidden="true"></span>
                      <span v-else class="chat-stage-activity-dot" aria-hidden="true"></span>
                    </span>
                    <div>
                      <strong>{{ activity.title }}<span v-if="activity.count > 1"> × {{ activity.count }}</span></strong>
                      <span v-if="['incomplete', 'unrecorded', 'error', 'timeout'].includes(activity.state) && !activity.title.includes(activity.statusLabel)"
                        class="chat-stage-activity-status">{{ activity.statusLabel }}</span>
                      <p v-if="activity.critical || activity.summary">{{ activity.detail }}</p>
                    </div>
                    <time v-if="activity.observedAt">{{ activity.timeLabel }}</time>
                  </div>
              </div>
            </details>
            <OpenCodeActivityLog :rows="stage.liveActivity" :completed="!isExecutionRunning(message)" />
            <div v-if="stage.sections.length" role="log" aria-live="polite" aria-relevant="additions text" :aria-label="`${stage.title}成果`">
              <div class="chat-stage-markdown">
                <template v-for="section in stage.sections" :key="section.key">
                  <section v-if="section.interaction?.type === 'TEXT_INPUT'" class="chat-stage-query">
                    <h5>{{ section.interaction.title }}</h5>
                    <p v-if="section.interaction.description">{{ section.interaction.description }}</p>
                    <form v-if="section.interaction.state === 'OPEN' && !message.executionTerminal"
                      class="chat-stage-input-form"
                      @submit.prevent="submitInteraction(message, stage, section.interaction, $event.currentTarget)">
                      <textarea name="value" :aria-label="section.interaction.title" required rows="2" maxlength="2000"
                        :disabled="message.interactionSubmitting" @input="$event.target.form.removeAttribute('data-request-id')" />
                      <button type="submit" :disabled="message.interactionSubmitting">提交并继续</button>
                      <p v-if="message.interactionError" role="alert">{{ message.interactionError }}</p>
                    </form>
                    <p v-else role="status">{{ section.interaction.state === 'APPLIED' ? '补充要求已应用'
                      : section.interaction.state === 'RESPONDED' ? '已接收，等待应用' : '此问题已停止接收响应' }}</p>
                  </section>
                  <section v-else-if="section.interaction?.type === 'INFORMATION'" class="chat-stage-query chat-stage-information">
                    <h5>{{ section.interaction.title }}</h5>
                    <p v-if="section.interaction.description">{{ section.interaction.description }}</p>
                    <ul v-if="section.interaction.items.length">
                      <li v-for="(item, index) in section.interaction.items" :key="index">
                        <strong>{{ item.label }}</strong>
                        <p v-if="item.description">{{ item.description }}</p>
                      </li>
                    </ul>
                    <template v-if="section.interaction.expectedDeliverables.length">
                      <h5>预期交付成果</h5>
                      <ul>
                        <li v-for="(item, index) in section.interaction.expectedDeliverables" :key="index">{{ item }}</li>
                      </ul>
                    </template>
                  </section>
                  <section v-else-if="section.queryResult" class="chat-stage-query chat-stage-query-preview">
                    <h5>{{ section.queryResult.title }}</h5>
                    <details v-if="section.queryResult.assetId" class="chat-stage-snapshot"
                      @toggle.self="$event.currentTarget.open && openedSnapshots.add(section.queryResult.assetId)">
                      <summary>分页查看已保存的 {{ section.queryResult.count }} 条记录</summary>
                      <AssetDataPreview v-if="openedSnapshots.has(section.queryResult.assetId)"
                        :key="section.queryResult.assetId" :asset-id="section.queryResult.assetId" mode="rows"
                        :request-options="{workspaceContext}" />
                    </details>
                    <p v-else-if="section.queryResult.count === 0">查询已完成，未匹配到记录。</p>
                    <template v-else>
                      <p v-if="section.queryResult.count > section.queryResult.rows.length + section.queryResult.sources.length">
                        显示 {{ section.queryResult.rows.length || section.queryResult.sources.length }} 条预览，
                        查询返回 {{ section.queryResult.count }} 条。
                      </p>
                      <ExplorationDataTable v-if="section.queryResult.rows.length" :table="section.queryResult" :paginate="false" />
                      <ul v-if="section.queryResult.sources.length" class="chat-stage-query-sources">
                        <li v-for="(source, index) in section.queryResult.sources" :key="index">
                          <a v-if="source.url" :href="source.url" target="_blank" rel="noopener noreferrer">{{ source.title }}</a>
                          <strong v-else>{{ source.title }}</strong>
                          <p v-if="source.excerpt">{{ source.excerpt }}</p>
                        </li>
                      </ul>
                    </template>
                  </section>
                  <ReportMarkdown
                    v-else
                    class="message-markdown"
                    :content="section.text"
                    :collapse-thinking="true"
                    :render-markdown="content => renderMarkdown(content, message, true)"
                    @click="handleMarkdownClick($event, message)"
                  />
                </template>
              </div>
            </div>
            <StageReviewCard
              v-if="stage.replayComplete && (stage.sections.length || stage.answerPreview) && stage.state === 'PENDING' && !message.executionTerminal"
              :key="stageReplayKey(message, stage)"
              :stage="stage.stage"
              :question="stageReplayTargets.get(message.id)?.question || ''"
              :busy="message.stageReviewSubmitting === stage.stage"
              :error="message.stageReviewError"
              @decision="$emit('stage-review', { message, stage, ...$event })"
            />
            <p v-else-if="stage.state === 'APPROVED'" class="chat-stage-choice-label">
              {{ stage.stage === 'DELIVER' ? '已确认交付' : '已选择继续' }}
            </p>
            <p v-else-if="stage.state === 'STOPPED'" class="chat-stage-choice-label">已选择否，可继续更正需求</p>
          </article>
        </section>
        <template v-if="!modelProgress(message).present && !stageActivityTargets.has(message.id) && !stageReplayTargets.has(message.id)
          && (shouldShowSteps(message) || (!businessCanvas && message.role === 'assistant' && message.streaming))">
          <section v-for="workbench in [executionWorkbench(message)]" :key="`workbench-${message.id}`"
            class="runtime-execution-panel task-workbench" :class="[workbench.status, {collapsed: !executionStepsExpanded(message)}]"
            aria-label="任务执行工作台">
            <header class="workbench-header">
              <span class="workbench-emblem" aria-hidden="true">↗</span>
              <div class="workbench-heading"><h3>{{ businessCanvas ? '执行进度' : workbenchTitle(message) }}</h3><small>{{ runtimeRunId(message) }}</small></div>
              <span class="workbench-status" role="status" aria-live="polite"><span v-if="workbenchIsRunning(workbench)" class="workbench-spinner" aria-hidden="true"></span>{{ workbench.statusLabel }}</span>
              <button v-if="executionStepsCollapsible(message)" type="button" class="runtime-collapse-button"
                :aria-expanded="executionStepsExpanded(message).toString()" aria-label="展开或收起执行工作台"
                @click="toggleExecutionSteps(message)"><ChevronDown v-if="executionStepsExpanded(message)" :size="16"/><ChevronRight v-else :size="16"/></button>
            </header>
            <dl class="workbench-metrics">
              <div title="从最近一次进入当前阶段的真实事件开始计算"><dd>{{ workbench.phaseElapsedLabel }}</dd><dt>当前阶段用时</dt></div>
              <div title="从 Runtime 任务创建开始计算，包含授权、准备和子任务执行"><dd>{{ workbench.elapsedLabel }}</dd><dt>任务总用时</dt></div>
              <div title="仅统计已同步的独立完成回执，缺失历史时显示未同步"><dd>{{ workbench.completedOperations ?? '未同步' }}</dd><dt>已确认操作</dt></div>
            </dl>
            <div class="workbench-phase-heading"><strong>当前阶段：{{ workbench.phaseTitle }}</strong><span>根据实际动作更新，可返回之前阶段</span></div>
            <ol class="workbench-phase-strip" aria-label="业务阶段状态">
              <li v-for="phase in workbench.steps" :key="phase.id" :class="phase.status"
                :title="`${phase.title} · ${executionStatusLabel(phase.status)}${phase.detail ? '：'+phase.detail : ''}`"><span class="sr-only">{{ phase.number }}/{{ phase.total }} {{ phase.title }} · {{ executionStatusLabel(phase.status) }}</span></li>
            </ol>
            <div v-show="executionStepsExpanded(message)" class="workbench-details">
              <div v-if="workbench.alerts.length || workbench.reason" class="workbench-alerts" role="alert">
                <p v-if="workbench.reason">{{ workbench.reason }}</p><p v-for="alert in workbench.alerts" :key="alert">{{ alert }}</p>
              </div>
              <section class="workbench-activity" aria-label="实时执行动态">
                <header><h4><span :class="workbenchIsRunning(workbench) ? 'workbench-spinner' : ['workbench-live-dot', workbench.status]" aria-hidden="true"></span>实时执行动态</h4><small>最新活动：{{ workbench.latestActivityLabel }}</small></header>
                <p class="workbench-current"><strong>{{ workbench.status === 'unconfirmed' ? '最后已知活动：' : '' }}{{ workbench.currentActivity }}</strong><small>{{ workbench.transportLabel }} · {{ workbench.currentEvidenceLabel }}</small></p>
                <div v-if="workbench.visibleActivities.length" v-follow-activity="activityRevision(workbench)"
                  class="workbench-event-scroll" role="log" aria-label="交互事件日志" aria-live="polite" aria-relevant="additions text" tabindex="0">
                  <ol class="workbench-activity-list">
                    <li v-for="operation in chronologicalActivities(workbench)" :key="operation.id" :class="operation.state" :role="operation.critical ? 'alert' : undefined">
                      <time class="workbench-operation-time">{{ operation.timeLabel }}</time>
                      <span :class="workbenchIsRunning(workbench) && ['active', 'waiting', 'retrying'].includes(operation.state) ? 'workbench-spinner' : 'workbench-operation-dot'" aria-hidden="true"></span>
                      <div><strong>{{ operation.title }}<span v-if="operation.count > 1"> × {{ operation.count }}</span></strong><small>{{ operation.detail }}</small></div>
                      <em>{{ operation.statusLabel }} · {{ operation.durationLabel }}</em>
                    </li>
                  </ol>
                </div>
                <p v-else class="workbench-empty">等待交互事件…</p>
              </section>
              <details class="workbench-diagnostics"><summary>查看耗时与运行依据</summary>
                <dl class="workbench-timings"><div v-for="timing in workbench.timings" :key="timing.kind"><dt>{{ timing.label }}</dt><dd>{{ timing.durationLabel }}</dd></div></dl>
                <p>分类时长按已记录的开始、结束事件计算，同类并行区间去重；分类之间可能重叠，不相加为累计运行时间。执行观察时长从首次确认状态起算。</p>
                <p>最近状态同步：{{ workbench.lastHeartbeatLabel }}。连接正常仅代表状态通道可用，不证明底层操作已完成。</p>
                <p>页面长时间提醒阈值：{{ workbench.warningThresholdLabel }}；该提醒不会改变任务终态或发起重试。</p>
                <ol><li v-for="operation in workbench.allActivities" :key="operation.id"><code>{{ operation.operationId }}</code><span>事件序号 {{ operation.sequence }} · {{ operation.timeLabel }} · {{ operation.statusLabel }}</span></li></ol>
              </details>
              <details class="workbench-diagnostics" @toggle="toggleRawLogs(message,$event)"><summary>展开原始技术日志（{{ (message.steps || []).length }} 条）</summary>
                <template v-if="rawLogLimits[message.id]">
                  <ol><li v-for="(event,index) in (message.steps || []).slice(0,rawLogLimits[message.id])" :key="event.eventId || index"><pre>{{ formatRawLog(event) }}</pre></li></ol>
                  <button v-if="rawLogLimits[message.id] < (message.steps || []).length" type="button" @click="rawLogLimits[message.id] += 100">继续加载日志</button>
                </template>
              </details>
            </div>
          </section>
        </template>
        <template v-if="message.role === 'assistant'">
          <div v-for="progress in [modelProgress(message)]" v-show="progress.active || progress.summary"
            :key="`model-progress-${message.id}`" class="chat-model-progress">
            <p v-if="progress.active" role="status"><span class="workbench-spinner" aria-hidden="true"></span>
              {{ progress.label }}
            </p>
            <div v-if="progress.summary" class="chat-model-summary">
              <span>思考摘要</span>
              <p>{{ progress.summary }}</p>
            </div>
          </div>
        </template>
        <section v-for="view in browserViews(message)" :key="'browser-' + message.id" class="chat-browser-view" aria-live="polite">
          <header><strong>{{ view.system }}</strong><small>{{ view.operationMode === 'EDIT' ? '允许编辑' : '只读浏览' }}{{ view.terminal ? ' · 本轮已结束' : '' }}</small></header>
          <p v-if="view.page?.title || view.page?.section">浏览页面 · {{ view.page.title }}<b v-if="view.page.section && view.page.section !== view.page.title"> / {{ view.page.section }}</b></p>
          <p class="browser-current"><strong>{{ view.terminal ? '最后操作' : view.history[0].status === '进行中' ? '正在操作' : '最近操作' }}</strong>　{{ view.history[0].action }} · {{ view.history[0].status }}</p>
          <div v-if="view.page?.labels?.length">页面可见项<span v-for="item in view.page.labels" :key="item">{{ item }}</span></div>
          <details>
            <summary>操作记录（{{ view.history.length }}） · {{ view.history[0].time }}</summary>
            <p v-for="(step,i) in view.history" :key="i">{{ step.time }}　{{ step.action }} · {{ step.status }}</p>
            <small>仅显示最近 6 次操作。{{ view.terminal ? '可继续提问，新任务将重新请求授权。' : '可随时停止本轮任务。' }}</small>
          </details>
        </section>
        <NativeQuestionForm v-for="question in nativeQuestions(message)" :key="question.id"
          :question="question" :respond="reply => answerNativeQuestion(message, reply)" />
        <p v-if="isStoppedMessage(message)" class="chat-stop-notice" role="status">已停止。停止前生成的内容可能不完整。</p>
        <section v-if="message.role === 'assistant' && liveResultItems(message)" class="analysis-live-preview chat-live-results"
          aria-label="阶段性成果">
          <h4>阶段性成果</h4>
          <details v-for="output in [...liveResultItems(message).stdout].reverse()" :key="output" open>
            <summary>Python 输出</summary>
            <pre>{{ output }}</pre>
          </details>
          <article v-for="file in liveReportFiles(message)" :key="file.path">
            <figure v-if="file.kind === 'png'">
              <img :src="'data:image/png;base64,' + file.content" :alt="file.path.split('/').at(-1)" />
              <figcaption>{{ file.path.split('/').at(-1) }}</figcaption>
            </figure>
            <div v-else-if="file.kind === 'md'" v-native-report-images="reportImageScope(message, file.path)"
              class="message-markdown" v-html="renderLiveReport(file.content)"></div>
            <template v-else-if="file.kind === 'html'">
              <iframe sandbox="" :title="file.path.split('/').at(-1)" :srcdoc="file.preview"></iframe>
              <button type="button" :disabled="!pdfExportAllowed" @click="downloadLiveReport(file)">下载 {{ file.path.split('/').at(-1) }}</button>
            </template>
          </article>
        </section>
        <section v-if="archivedJsonPreview(message) && !recoveredJsonReport(message) || archivedResultError === message.id"
          class="analysis-live-preview chat-archived-results" aria-label="分析成果">
          <p v-if="archivedResultError === message.id" role="status">成果读取失败，请重试。</p>
          <JsonResultPreview v-if="archivedJsonPreview(message) && !recoveredJsonReport(message)" :key="archivedJsonPreview(message).fileId"
            :result="archivedJsonPreview(message)" />
        </section>
        <div v-if="hasDeliveryContent(message) || recoveredHtmlReport(message) || recoveredJsonReport(message) || archivedResultMarkdown(message) || recoveredNativeAnswer(message) || analysisPreview(message) || standaloneReportImages(message).length"
          v-native-report-images="reportImageScope(message)"
          class="message-delivery-content">
        <HtmlReportFrame v-if="recoveredHtmlReport(message)" :report="recoveredHtmlReport(message)"
          :versions="liveResults.get(message.id)?.htmlVersions" @select-version="selectReportVersion(message, $event)"
          @image-paths="(paths, displayed) => reportImages(message, paths, displayed)">
          <template #fallback>
            <div v-if="recoveredNativeAnswer(message)" class="message-markdown native-recovered-answer"
              v-html="renderLiveReport(recoveredNativeAnswer(message))"></div>
            <div v-else-if="recoveredJsonReport(message)?.markdown" class="message-markdown"
              v-html="renderLiveReport(recoveredJsonReport(message).markdown)"></div>
            <JsonResultPreview v-else-if="recoveredJsonReport(message)" :result="recoveredJsonReport(message)" />
          </template>
        </HtmlReportFrame>
        <div v-else-if="recoveredNativeAnswer(message)" class="message-markdown native-recovered-answer"
          v-html="renderLiveReport(recoveredNativeAnswer(message))"></div>
        <div v-else-if="recoveredJsonReport(message)?.markdown" class="message-markdown"
          v-html="renderLiveReport(recoveredJsonReport(message).markdown)"></div>
        <JsonResultPreview v-else-if="recoveredJsonReport(message)" :result="recoveredJsonReport(message)" />
        <EnterpriseUiArtifactRenderer
          v-else-if="message.role === 'assistant' && messageRenderArtifact(message) && !messageVisualReport(message)?.htmlReport"
          :artifact="messageRenderArtifact(message)"
          @click="handleMarkdownClick($event, message)"
          @drill-down="handleVisualizationDrillDown(message, $event)"
          :preferences="visualizationPreferences(message)"
          @preference-change="handleVisualizationPreference(message, $event)"
          @table-chart="openChartAnalysisModal($event, message)"
        />
        <PythonVisualReport
          v-else-if="
            message.role === 'assistant' && messageVisualReport(message)
          "
          :report="messageVisualReport(message)"
          :fallback-markdown="message.content || ''"
        />
        <ReportMarkdown
          v-else-if="messageHasRenderableContent(message)"
          class="message-markdown"
          :content="messageDisplayText(message)"
          :collapse-thinking="message.role === 'assistant'"
          :render-markdown="
            (content) => renderMarkdown(content, message, content !== messageDisplayText(message))
          "
          @drill-down="handleVisualizationDrillDown(message, $event)"
          :preferences="visualizationPreferences(message)"
          @preference-change="handleVisualizationPreference(message, $event)"
          @click="handleMarkdownClick($event, message)"
        />
        <div v-else-if="archivedResultMarkdown(message)" class="message-markdown archived-result-markdown"
          v-html="renderLiveReport(archivedResultMarkdown(message))"></div>
        <LiveAnalysisPreview v-else-if="analysisPreview(message)" :content="analysisPreview(message)"
          :label="stageReplayTargets.get(message.id)?.cards.some(stage => stage.answerPreview) ? '分析成果预览' : 'Agent 过程输出'"
          :render-markdown="content => renderMarkdown(content, message, true)"
          @click="handleMarkdownClick($event, message)" />
        <figure v-for="image in standaloneReportImages(message)" :key="image.path" class="message-report-chart">
          <span class="chat-report-image" :data-chat-report-image="image.path">{{ image.name }}</span>
        </figure>
        </div>
        </div>
        <section v-if="followUpQuestions(message).length" class="next-analysis" aria-label="下一步分析建议">
          <strong>下一步分析建议</strong>
          <button v-for="question in followUpQuestions(message)" :key="question" type="button"
            :disabled="loading" title="填入输入框，编辑后发送" @click="$emit('select-follow-up', question)">
            <span>{{ question }}</span><span aria-hidden="true">↗</span>
          </button>
        </section>
        <button v-for="file in browserExports(message)" :key="file.id" type="button"
          class="script-download" :title="'SHA-256 ' + file.sha256" @click="downloadScript(message, file)">
          <span class="script-format">{{ file.fileName.split('.').pop().toUpperCase() }}</span>
          <span class="script-detail"><strong>{{ file.fileName }}</strong>
            <small>{{ file.sourceRef === 'browser-export:selection' ? '编辑器正文导出' : file.fileName.endsWith('.xlsx') ? '浏览器导出 · 请核对数据范围' : '原站下载' }} · {{ file.size }} 字节</small>
          </span>
          <span class="script-action">↓ 下载</span>
        </button>
        <section
          v-if="
            message.role === 'assistant' &&
            !message.streaming &&
            metadataTableCatalog(message).rows.length
          "
          class="metadata-catalog-section"
          :class="{ expanded: metadataCatalogExpanded(message) }"
        >
          <header class="metadata-catalog-toggle-header">
            <button
              type="button"
              :aria-expanded="metadataCatalogExpanded(message).toString()"
              @click="toggleMetadataCatalog(message)"
            >
              <span class="metadata-catalog-heading">
                <ChevronDown v-if="metadataCatalogExpanded(message)" :size="14" />
                <ChevronRight v-else :size="14" />
                <strong>工具命中的物理表</strong>
              </span>
              <small>
                共命中 {{ metadataTableCatalog(message).totalMatched }} 张，当前展示
                {{ metadataTableCatalog(message).rows.length }} 张
                <template v-if="metadataTableCatalog(message).catalogTruncated"
                  >，结果已截断</template
                >
              </small>
            </button>
          </header>
          <div v-show="metadataCatalogExpanded(message)" class="metadata-catalog-table-scroll">
            <table class="metadata-catalog-table">
              <thead>
                <tr>
                  <th>#</th>
                  <th>数据库</th>
                  <th>Schema</th>
                  <th>物理表名</th>
                  <th>表说明</th>
                  <th>匹配分</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in metadataTableCatalog(message).rows" :key="row.id">
                  <td>{{ row.index }}</td>
                  <td>{{ row.database || "-" }}</td>
                  <td>{{ row.schema || "-" }}</td>
                  <td
                    ><code>{{ row.tableName }}</code></td
                  >
                  <td>{{ row.tableComment || "-" }}</td>
                  <td>{{ row.score || "-" }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
        <div
          v-if="
            message.role === 'assistant' &&
            !message.streaming &&
            metadataColumnSections(message).length
          "
          class="metadata-column-sections"
        >
          <section
            v-for="section in metadataColumnSections(message)"
            :key="section.id"
            class="metadata-column-section"
          >
            <header>
              <div>
                <strong>{{ section.title }}</strong>
                <small v-if="section.comment">{{ section.comment }}</small>
              </div>
              <span>{{ section.columns.length }} 个字段</span>
            </header>
            <div class="metadata-column-table-scroll">
              <table class="metadata-column-table">
                <thead>
                  <tr>
                    <th>#</th>
                    <th>真实字段名</th>
                    <th>类型</th>
                    <th>键</th>
                    <th>可空</th>
                    <th>字段说明</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="column in section.columns" :key="column.id">
                    <td>{{ column.ordinal }}</td>
                    <td
                      ><code>{{ column.name }}</code></td
                    >
                    <td>{{ column.type || "-" }}</td>
                    <td>{{ column.key || "-" }}</td>
                    <td>{{ column.nullable }}</td>
                    <td>{{ column.comment || "-" }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>
        </div>
        <details
          v-if="
            message.role === 'assistant' &&
            messageVisualizationSpec(message) &&
            !message.streaming &&
            !hasComposedAnalysisReport(message) &&
            isCollapsibleRawDataVisualization(messageVisualizationSpec(message))
          "
          class="supporting-dataset-attachment"
          :open="messageVisualizationSpec(message)?.ui?.defaultCollapsed === false"
        >
          <summary>{{
            rawDataVisualizationToggleLabel(messageVisualizationSpec(message))
          }}</summary>
          <VisualizationRenderer
            :spec="messageVisualizationSpec(message)"
            :preference="visualizationPreference(message, 'attachment')"
            @drill-down="handleVisualizationDrillDown(message, $event)"
            @preference-change="
              handleVisualizationPreference(message, { slot: 'attachment', preference: $event })
            "
          />
        </details>
        <VisualizationRenderer
          v-else-if="
            message.role === 'assistant' &&
            messageVisualizationSpec(message) &&
            !message.streaming &&
            !hasComposedAnalysisReport(message)
          "
          :spec="messageVisualizationSpec(message)"
          :preference="visualizationPreference(message, 'attachment')"
          @drill-down="handleVisualizationDrillDown(message, $event)"
          @preference-change="
            handleVisualizationPreference(message, { slot: 'attachment', preference: $event })
          "
        />
        <div v-if="message.latencyMs" class="message-extra">耗时 {{ message.latencyMs }}ms</div>
        <ResponseReferences
          v-if="
            message.role === 'assistant' &&
            !message.streaming &&
            !isExecutionRunning(message) &&
            message.status !== 'waiting'
          "
          :sources="message.sources || []"
          :citations="[...(message.uiResponse?.citations || []), ...(message.citations || [])]"
          :evidence-premises="message.evidencePremises || []"
          :tool-traces="message.traces || []"
          :conflicts="
            message.evidenceConflicts ||
            message.evidenceManifest?.conflicts ||
            message.uiResponse?.evidenceConflicts ||
            []
          "
          :knowledge-context="message.knowledgeContext || {}"
          :actions-available="canShowEvaluation(message) || canExportMessagePdf(message)"
          compact
          @click="handleMarkdownClick($event, message)"
        >
          <template #actions>
            <div
              v-if="canShowEvaluation(message) || canExportMessagePdf(message)"
              class="message-feedback"
              aria-label="回答操作"
            >
              <template v-if="canShowEvaluation(message)">
                <button
                  v-for="option in feedbackOptions"
                  :key="option.value"
                  type="button"
                  class="message-feedback-button"
                  :class="{ unresolved: option.value === 'unresolved' }"
                  :disabled="message.feedbackSubmitting"
                  :title="`评价为${option.label}`"
                  @click="$emit('feedback', { message, action: option.value })"
                >
                  <CircleX v-if="option.value === 'unresolved'" :size="16" stroke-width="2.2" />
                  <CircleCheck v-else :size="16" stroke-width="2.2" />
                  <span>{{ option.label }}</span>
                </button>
              </template>
              <button
                v-if="canExportMessagePdf(message)"
                type="button"
                class="message-feedback-button"
                :disabled="exportingPdfMessageId === message.id"
                :title="exportingPdfMessageId === message.id ? '正在生成PDF' : '导出当前回答为PDF'"
                @click="exportMessagePdf(message, $event)"
              >
                <FileDown :size="16" stroke-width="2.2" />
                <span>{{ exportingPdfMessageId === message.id ? "导出中" : "导出PDF" }}</span>
              </button>
            </div>
          </template>
        </ResponseReferences>
        <p v-if="message.feedbackTime" class="message-feedback-done">感谢评价</p>
        <p v-if="message.feedbackError" class="message-feedback-error">{{
          message.feedbackError
        }}</p>
        <p v-if="pdfExportErrorMessageId === message.id" class="message-feedback-error">
          PDF 导出失败，请稍后重试
        </p>
      </div>
    </article>

    <article v-if="loading && !hasStreamingMessage && !hasTaskProgressMessage" class="chat-message assistant thinking-message">
      <div class="message-avatar">助手</div>
      <div class="message-bubble loading-bubble" aria-label="灵动智策正在启动任务">
        <div class="thinking-brief" aria-hidden="true">
          <span></span>
          <span></span>
          <span></span>
        </div>
        <div class="thinking-copy">
          <strong>1/5 接收任务</strong>
          <small>任务已提交，正在等待执行状态。</small>
        </div>
      </div>
    </article>

    <div v-if="reasoningModal" class="reasoning-modal-backdrop" role="presentation">
      <section class="reasoning-modal" role="dialog" aria-modal="true" aria-label="Reasoning path">
        <header>
          <div>
            <span>Reasoning Path</span>
            <h2>{{ reasoningModal.title }}</h2>
          </div>
          <button
            type="button"
            class="app-dialog-close"
            aria-label="关闭"
            title="关闭"
            @click="closeReasoningModal"
            >×</button
          >
        </header>

        <div class="reasoning-modal-metrics">
          <span v-for="metric in reasoningModal.metrics" :key="metric.label">
            {{ metric.label }} <b>{{ metric.value }}</b>
          </span>
        </div>

        <section class="reasoning-modal-section">
          <strong>Selected path</strong>
          <div class="reasoning-modal-path">
            <span v-for="(node, index) in reasoningModal.pathNodes" :key="node.id">
              <b>{{ node.id }}</b>
              <small>{{ node.confidence }}</small>
              <i v-if="index < reasoningModal.pathNodes.length - 1">-&gt;</i>
            </span>
          </div>
        </section>

        <section class="reasoning-modal-section">
          <strong>Path edges</strong>
          <ul>
            <li
              v-for="edge in reasoningModal.pathEdges"
              :key="`${edge.from}-${edge.to}-${edge.type}`"
            >
              <span>{{ edge.from }} -> {{ edge.to }}</span>
              <small>{{ edge.type }} / {{ edge.confidence }}</small>
              <p v-if="edge.reasoning">{{ edge.reasoning }}</p>
            </li>
            <li v-if="!reasoningModal.pathEdges.length" class="empty">No path edge available.</li>
          </ul>
        </section>

        <section class="reasoning-modal-section">
          <strong>Conflict resolution</strong>
          <ul>
            <li v-for="item in reasoningModal.conflicts" :key="item.edge">
              <span>{{ item.edge }}</span>
              <small>{{ item.confidence }}</small>
              <p>{{ item.decision }}</p>
            </li>
            <li v-if="!reasoningModal.conflicts.length" class="empty"
              >No conflict evidence participated in the selected path.</li
            >
          </ul>
        </section>

        <section class="reasoning-modal-section">
          <strong>Decision trace</strong>
          <ul>
            <li v-for="item in reasoningModal.explanation" :key="item">{{ item }}</li>
          </ul>
        </section>
      </section>
    </div>

    <div
      v-if="chartAnalysisModal"
      class="result-chart-modal-backdrop"
      :class="{ floating: chartAnalysisFloating, fullscreen: chartAnalysisFullscreen }"
      role="presentation"
    >
      <section
        class="result-chart-modal"
        :class="{ floating: chartAnalysisFloating, fullscreen: chartAnalysisFullscreen }"
        role="dialog"
        :aria-modal="(!chartAnalysisFloating).toString()"
        aria-label="查询结果图形分析"
        :style="chartAnalysisWindowStyle()"
      >
        <header
          :class="{ draggable: chartAnalysisFloating && !chartAnalysisFullscreen }"
          @pointerdown="startChartAnalysisDrag"
        >
          <div>
            <span>图形分析</span>
            <h2>{{ chartAnalysisActiveDataset()?.title || chartAnalysisModal.title }}</h2>
          </div>
          <div class="result-chart-window-actions" aria-label="图形分析窗口操作">
            <button
              type="button"
              :class="{ active: chartAnalysisFloating }"
              :title="chartAnalysisFloating ? '停靠窗口' : '浮动窗口'"
              :aria-label="chartAnalysisFloating ? '停靠窗口' : '浮动窗口'"
              @click="toggleChartAnalysisFloating"
            >
              <PinOff v-if="chartAnalysisFloating" :size="16" />
              <Pin v-else :size="16" />
            </button>
            <button
              type="button"
              :title="chartAnalysisFullscreen ? '退出全屏' : '全屏'"
              :aria-label="chartAnalysisFullscreen ? '退出全屏' : '全屏'"
              @click="toggleChartAnalysisFullscreen"
            >
              <Minimize2 v-if="chartAnalysisFullscreen" :size="16" />
              <Maximize2 v-else :size="16" />
            </button>
            <button
              type="button"
              class="app-dialog-close"
              aria-label="关闭"
              title="关闭"
              @click="closeChartAnalysisModal"
            >
              <X :size="18" />
            </button>
          </div>
        </header>

        <nav
          v-if="chartAnalysisDatasetCount() > 1"
          class="result-chart-dataset-tabs"
          aria-label="数据集切换"
        >
          <button
            v-for="dataset in chartAnalysisModal.datasets"
            :key="dataset.id"
            type="button"
            :class="{ active: dataset.id === chartAnalysisModal.activeDatasetId }"
            @click="setChartAnalysisDataset(dataset.id)"
          >
            <span>{{ dataset.title }}</span>
            <small>{{ dataset.rows.length }} 行 / {{ dataset.columns.length }} 个字段</small>
          </button>
        </nav>

        <section class="result-chart-collapsible" :class="{ open: chartAnalysisSettingsOpen }">
          <button
            type="button"
            class="result-chart-collapsible-toggle"
            @click="toggleChartAnalysisSettings"
          >
            <span>
              <ChevronDown v-if="chartAnalysisSettingsOpen" :size="16" />
              <ChevronRight v-else :size="16" />
              图表设置
            </span>
            <small>{{ chartAnalysisSemanticSummary() }}</small>
          </button>
          <div v-if="chartAnalysisSettingsOpen" class="result-chart-controls">
            <label>
              <span>图表类型</span>
              <select
                :value="chartAnalysisActiveDataset()?.chartType"
                @change="setChartField('chartType', $event.target.value)"
              >
                <option
                  v-for="option in chartTypeOptions()"
                  :key="option.value"
                  :value="option.value"
                >
                  {{ option.label }}
                </option>
              </select>
            </label>
            <label>
              <span>X 轴 / 维度</span>
              <select
                :value="chartAnalysisActiveDataset()?.xKey"
                @change="setChartField('xKey', $event.target.value)"
              >
                <option
                  v-for="column in chartAnalysisActiveDataset()?.columns || []"
                  :key="column"
                  :value="column"
                >
                  {{ column }}
                </option>
              </select>
            </label>
            <label>
              <span>Y 轴 / 指标</span>
              <select
                :value="chartAnalysisActiveDataset()?.yKey"
                @change="setChartField('yKey', $event.target.value)"
              >
                <option
                  v-for="column in chartAnalysisActiveDataset()?.columns || []"
                  :key="column"
                  :value="column"
                >
                  {{ column }}
                </option>
              </select>
            </label>
            <label>
              <span>分组字段</span>
              <select
                :value="chartAnalysisActiveDataset()?.groupKey"
                @change="setChartField('groupKey', $event.target.value)"
              >
                <option value="">不分组</option>
                <option
                  v-for="column in chartAnalysisActiveDataset()?.columns || []"
                  :key="column"
                  :value="column"
                >
                  {{ column }}
                </option>
              </select>
            </label>
          </div>
        </section>

        <section
          class="result-chart-collapsible result-chart-column-picker"
          :class="{ open: chartAnalysisColumnsOpen }"
          aria-label="下钻数据列"
        >
          <button
            type="button"
            class="result-chart-collapsible-toggle"
            @click="toggleChartAnalysisColumnsPanel"
          >
            <span>
              <ChevronDown v-if="chartAnalysisColumnsOpen" :size="16" />
              <ChevronRight v-else :size="16" />
              下钻数据列
            </span>
            <small
              >已选 {{ chartAnalysisActiveDataset()?.selectedColumns?.length || 0 }} /
              {{ chartAnalysisActiveDataset()?.columns?.length || 0 }}</small
            >
          </button>
          <div v-if="chartAnalysisColumnsOpen" class="result-chart-column-body">
            <div class="result-chart-column-actions">
              <button type="button" @click="selectAllChartAnalysisColumns">全选</button>
              <button type="button" @click="clearChartAnalysisColumns">清空</button>
            </div>
            <div class="result-chart-column-list">
              <label v-for="column in chartAnalysisActiveDataset()?.columns || []" :key="column">
                <input
                  type="checkbox"
                  :checked="chartAnalysisActiveDataset()?.selectedColumns?.includes(column)"
                  @change="toggleChartAnalysisColumn(column)"
                />
                <span>{{ column }}</span>
              </label>
            </div>
          </div>
        </section>
        <p
          v-if="chartAnalysisSemanticSummary() && chartAnalysisSettingsOpen"
          class="result-chart-semantics"
        >
          {{ chartAnalysisSemanticSummary() }}
        </p>

        <VisualizationRenderer
          v-if="chartAnalysisSpec()"
          :spec="chartAnalysisSpec()"
          :preference="{
            view: chartAnalysisActiveDataset()?.view,
            chartType: chartAnalysisActiveDataset()?.chartType,
          }"
          @drill-down="handleChartAnalysisDrillDown"
          @preference-change="handleChartAnalysisPreference"
        />

        <footer>
          <span
            >{{ chartAnalysisActiveDataset()?.rows?.length || 0 }} 行，{{
              chartAnalysisActiveDataset()?.columns?.length || 0
            }}
            个字段</span
          >
          <button
            type="button"
            :disabled="!chartAnalysisActiveDataset()?.selectedColumns?.length"
            @click="drillDownChartAnalysis"
            >下钻分析</button
          >
          <button type="button" @click="closeChartAnalysisModal">关闭</button>
        </footer>
        <span class="result-chart-resize-grip" aria-hidden="true"></span>
      </section>
    </div>
  </section>
</template>

<script src="../js/components/ChatMessageList.js"></script>

<style scoped>
.chat-browser-view { margin:12px 0; border:1px solid #cbdcf2; border-radius:12px; padding:12px 16px; font-size:14px; overflow-wrap:anywhere; }
.chat-browser-view header { display:flex; justify-content:space-between; gap:8px; }
.chat-browser-view small,.chat-browser-view div { color:#65748a; font-size:12px; }
.chat-browser-view span { display:inline-block; margin:4px; padding:2px 7px; border-radius:6px; background:#edf4ff; color:#284d88; }
.browser-current { margin:8px 0; color:#2459ac; }
.chat-browser-view details { margin-top:8px; font-size:13px; }
.chat-browser-view summary { cursor:pointer; color:#306ac2; }
.script-download {
  display: flex;
  align-items: center;
  gap: 12px;
  width: min(100%, 440px);
  padding: 12px 14px;
  margin: 12px 0;
  text-align: left;
  color: inherit;
  background: transparent;
  border: 1px solid #cbd5e1;
  border-radius: 12px;
  cursor: pointer;
}
.next-analysis { display: grid; gap: 7px; margin: 16px 0 10px; max-width: 44rem; font-size: 14px; }
.next-analysis strong { font-size: 13px; color: #64748b; }
.next-analysis button { display: flex; align-items: center; justify-content: space-between; gap: 16px;
  padding: 10px 14px; font: inherit; text-align: left; overflow-wrap: anywhere; border-radius: 12px;
  background: transparent; color: inherit; border: 1px solid #cbd5e1; cursor: pointer; }
.next-analysis button span:last-child { color: #3974db; }
.next-analysis button:hover:not(:disabled), .next-analysis button:focus-visible { border-color: #3974db; background: #3974db0d; }
.next-analysis button:disabled { opacity: .6; cursor: default; }
.script-download:hover { border-color: #2563eb; }
.script-format { padding: 12px 7px; background: #eaf2ff; color: #245bb8; border-radius: 8px; font-weight: 700; }
.script-detail { display: grid; gap: 4px; min-width: 0; }
.script-detail strong { overflow-wrap: anywhere; }
.script-detail small { color: #64748b; }
.script-action { margin-left: auto; color: #2563eb; white-space: nowrap; }
</style>
