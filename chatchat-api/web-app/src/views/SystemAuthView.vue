<template>
  <section class="auth-management">
    <div class="auth-management-inner">
      <header class="auth-heading">
        <div class="auth-heading-main">
          <span class="auth-heading-icon"><ShieldCheck :size="23" aria-hidden="true" /></span>
          <div><h1>认证管理</h1><p>管理平台登录方式、第三方认证源和本地账号绑定。</p></div>
        </div>
        <button v-if="settings?.policy" type="button" class="auth-policy-summary" @click="selectSection('policy')">
          <span>当前登录策略</span><strong>{{ policyLabels[settings.policy.mode] }}</strong>
        </button>
      </header>

      <nav class="auth-navigation" aria-label="认证管理">
        <button type="button" :aria-pressed="section === 'sources'" @click="selectSection('sources')"><KeyRound :size="16" aria-hidden="true" />认证源</button>
        <button v-if="settings?.policy" type="button" :aria-pressed="section === 'policy'" @click="selectSection('policy')"><SlidersHorizontal :size="16" aria-hidden="true" />登录策略</button>
        <button type="button" :aria-pressed="section === 'mapping'" @click="selectSection('mapping')"><UsersRound :size="16" aria-hidden="true" />外部账号映射</button>
        <button v-if="settings?.policy" type="button" :aria-pressed="section === 'audit'" @click="selectSection('audit')"><ClipboardList :size="16" aria-hidden="true" />认证审计</button>
        <button v-if="settings?.policy" type="button" :aria-pressed="section === 'open-pages'" @click="selectSection('open-pages')">页面开放管理</button>
      </nav>

      <p v-if="error" class="auth-feedback" data-tone="danger" role="alert">{{ error }}</p>
      <p v-if="notice" class="auth-feedback" data-tone="success" role="status">{{ notice }}</p>
      <div v-if="!settings && !error" class="auth-card auth-empty" role="status">正在加载认证配置…</div>

      <ExternalAccountMapping v-if="section === 'mapping' && settings" :providers="settings.providers" />
      <OpenPageManager v-if="section === 'open-pages' && settings?.policy" />

      <section v-if="section === 'sources' && settings && !editor" class="auth-card">
        <header class="auth-card-heading">
          <div><h2>认证源</h2><p>配置第三方身份验证。通过凭证测试后即可发布。</p></div>
          <button type="button" class="auth-button auth-button-primary" :disabled="busy" @click="editSource('')">
            <Plus :size="16" aria-hidden="true" />新建认证源
          </button>
        </header>
        <div v-if="settings.providers.length" class="auth-table-scroll">
          <table class="auth-table">
            <thead><tr><th>名称 / 编码</th><th>协议</th><th>状态</th><th>生效版本</th><th>草稿验证</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="item in settings.providers" :key="item.code">
                <td>
                  <div class="auth-table-title">
                    <strong>{{ item.draft.name }}</strong>
                    <span v-if="item.code === settings.policy?.defaultProvider" class="auth-badge" data-tone="info">默认</span>
                  </div>
                  <span class="auth-mono auth-muted">{{ item.code }}</span>
                </td>
                <td>{{ protocolLabels[item.draft.protocol] || item.draft.protocol }}</td>
                <td><span class="auth-badge" :data-tone="item.enabled ? 'success' : 'neutral'">
                  {{ item.enabled ? '已启用' : item.activeRevision == null ? '草稿' : '已停用' }}
                </span></td>
                <td>{{ item.activeRevision == null ? '未发布' : 'V' + item.activeRevision }}</td>
                <td>
                  <span>{{ item.testPassed == null ? '未验证' : item.testPassed ? '通过' : '失败' }}</span>
                  <span v-if="item.testedAt" class="auth-table-secondary">{{ new Date(item.testedAt * 1000).toLocaleString() }}</span>
                </td>
                <td class="auth-source-actions">
                  <button type="button" class="auth-button auth-button-text" :disabled="busy" @click="editSource(item.code)">修改</button>
                  <button type="button" class="auth-button auth-button-text auth-source-delete" :disabled="busy" @click="deleteSource(item)">删除</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="auth-empty">
          <span class="auth-empty-icon"><KeyRound :size="25" aria-hidden="true" /></span>
          <strong>暂无认证源</strong>
          <p>新建认证源后，即可为对接系统配置登录验证和外部账号映射。</p>
        </div>
      </section>

      <section v-if="section === 'sources' && settings && editor" class="auth-editor">
        <div class="auth-editor-heading">
          <button type="button" class="auth-button auth-button-text" :disabled="busy" @click="closeEditor">
            <ArrowLeft :size="16" aria-hidden="true" />返回认证源
          </button>
          <div>
            <h2>{{ provider ? provider.draft.name : '新建认证源' }}</h2>
            <p v-if="provider" class="auth-mono">{{ sourceCode }} · {{ protocolLabels[provider.draft.protocol] }}</p>
          </div>
        </div>
        <div v-if="provider" class="auth-editor-navigation" role="group" aria-label="认证源管理">
          <button type="button" :aria-pressed="editorSection === 'configuration'" @click="editorSection = 'configuration'">配置表单</button>
          <button type="button" :aria-pressed="editorSection === 'verification'" @click="editorSection = 'verification'">验证与发布</button>
          <button type="button" :aria-pressed="editorSection === 'history'" @click="editorSection = 'history'">历史版本</button>
        </div>

        <form v-if="editorSection === 'configuration'" class="auth-editor-form" @submit.prevent="run(saveDraft, '草稿已保存，可前往验证与发布。')">
          <section class="auth-card">
            <header class="auth-card-heading">
              <div>
                <h3>基本信息</h3>
                <p>为对接系统命名，选择认证方式及本地账号归属的租户。认证源编码与本地租户在创建后固定。</p>
              </div>
            </header>
            <div class="auth-form-grid">
        <label class="auth-field" v-if="!sourceCode">认证源编码<input v-model.trim="newCode" pattern="[a-z][a-z0-9\-]{0,62}" required /></label>
        <label class="auth-field">认证源名称<input v-model.trim="draft.name" maxlength="120" required /></label>
        <label class="auth-field">关联本地租户
          <select v-model="tenantId" required :disabled="Boolean(sourceCode) || tenants.length === 1">
            <option value="" disabled>选择本地租户</option>
            <option v-if="sourceCode && !tenants.some(tenant => tenant.id === tenantId)" :value="tenantId">{{ tenantId }}（不可用）</option>
            <option v-for="tenant in tenants" :key="tenant.id" :value="tenant.id">{{ tenant.tenantName }}{{ tenant.current ? '（当前租户）' : '' }}</option>
          </select>
        </label>
        <label class="auth-field">认证协议<select v-model="draft.protocol"><option v-for="item in settings.protocols" :key="item" :value="item">{{ protocolLabels[item] || item }}</option></select></label>
            </div>
          </section>
          <section class="auth-card">
            <header class="auth-card-heading">
              <div>
                <h3>协议配置</h3>
                <p>{{ protocolDescriptions[draft.protocol] }}</p>
              </div>
            </header>
            <div class="auth-form-grid">
        <label class="auth-field" v-if="draft.protocol !== 'SESSION_TOKEN'">签发方<input v-model.trim="draft.issuer" required /></label>
        <label class="auth-field" v-if="['JWT', 'TICKET'].includes(draft.protocol)">受众<input v-model.trim="draft.audience" required /></label>
        <label v-if="['JWT', 'OIDC'].includes(draft.protocol)" class="auth-field auth-field-wide">JWKS HTTPS 地址
          <input v-model.trim="draft.jwksUrl" type="url" :required="draft.protocol === 'OIDC'" />
        </label>
        <template v-if="draft.protocol === 'JWT'">
          <label class="auth-field">专用类型（typ）<input v-model.trim="draft.tokenType" required /></label>
          <label v-if="!draft.jwksUrl" class="auth-field auth-field-wide">RSA 公钥 PEM（RS256）
            <textarea v-model.trim="draft.publicKey" rows="6" required />
          </label>
        </template>
        <template v-if="draft.protocol === 'TICKET'">
          <label class="auth-field auth-field-wide">票据校验 HTTPS 地址<input v-model.trim="draft.ticket.endpoint" type="url" required /></label>
          <label class="auth-field">请求方式<select v-model="draft.ticket.method"><option>POST</option><option>GET</option></select></label>
          <label class="auth-field" v-if="draft.ticket.method === 'POST'">请求体格式
            <select v-model="draft.ticket.requestFormat"><option value="FORM">表单</option><option>JSON</option></select>
          </label>
          <label class="auth-field">票据请求参数<input v-model.trim="draft.ticket.parameter" required /></label>
          <label class="auth-field auth-field-wide">非敏感固定请求参数（JSON）<textarea v-model="ticketParams" rows="3" /></label>
          <label class="auth-field auth-field-wide">非敏感请求头（JSON，仅 X-Auth-*）<textarea v-model="ticketHeaders" rows="3" /></label>
          <label class="auth-field">校验成功字段<input v-model.trim="draft.ticket.successPath" required /></label>
          <label class="auth-field">签发方字段<input v-model.trim="draft.ticket.issuerPath" required /></label>
          <label class="auth-field">受众字段<input v-model.trim="draft.ticket.audiencePath" required /></label>
          <label class="auth-field">过期时间字段<input v-model.trim="draft.ticket.expiresAtPath" required /></label>
          <label class="auth-field">客户端标识<input v-model.trim="draft.ticket.clientId" /></label>
          <label class="auth-field">客户端密钥文件引用<input v-model.trim="draft.ticket.secretRef" autocomplete="off" /></label>
          <label class="auth-field">超时（毫秒）<input v-model.number="draft.ticket.timeoutMillis" type="number" min="100" max="5000" required /></label>
        </template>
        <template v-if="draft.protocol === 'SESSION_TOKEN'">
          <label class="auth-field auth-field-wide">会话校验 HTTP / HTTPS 地址
            <input v-model.trim="draft.sessionToken.endpoint" type="url" required />
          </label>
          <label class="auth-field">请求方式<select v-model="draft.sessionToken.method"><option>GET</option><option>POST</option></select></label>
          <label class="auth-field">Token 请求头<input v-model.trim="draft.sessionToken.headerName" required /></label>
          <label class="auth-field">请求头前缀<input v-model.trim="draft.sessionToken.headerScheme" placeholder="留空直接传 Token" /></label>
          <label class="auth-field auth-field-wide">对接系统门户 HTTP / HTTPS 来源（可选）
            <input v-model.trim="draft.sessionToken.portalOrigin" type="url" placeholder="https://portal.example.com" />
          </label>
          <fieldset class="auth-field-wide">
            <legend>iframe 嵌入</legend>
            <label><input v-model="draft.sessionToken.embed.enabled" type="checkbox" /> 允许上述门户嵌入</label>
            <template v-if="draft.sessionToken.embed.enabled">
              <label><input v-model="draft.sessionToken.embed.hideNavigation" type="checkbox" /> 隐藏平台导航</label>
              <label><input v-model="draft.sessionToken.embed.hideSidebar" type="checkbox" /> 隐藏侧边栏</label>
              <label><input v-model="draft.sessionToken.embed.hideLogout" type="checkbox" /> 隐藏退出按钮</label>
              <p>发布后使用以下地址嵌入。门户须通过 postMessage 传递会话凭证。</p>
              <code>&lt;iframe src="{{ platformOrigin }}/index.html?externalProvider={{ encodeURIComponent(sourceCode) }}&amp;embed=iframe"&gt;&lt;/iframe&gt;</code>
            </template>
          </fieldset>
        </template>
        <template v-if="draft.protocol === 'OIDC'">
          <label class="auth-field auth-field-wide">授权 HTTPS 地址<input v-model.trim="draft.oidc.authorizationEndpoint" type="url" required /></label>
          <label class="auth-field auth-field-wide">令牌 HTTPS 地址<input v-model.trim="draft.oidc.tokenEndpoint" type="url" required /></label>
          <label class="auth-field auth-field-wide">UserInfo HTTPS 地址（可选）<input v-model.trim="draft.oidc.userInfoEndpoint" type="url" /></label>
          <label class="auth-field auth-field-wide">平台回调 HTTPS 地址<input v-model.trim="draft.oidc.redirectUri" type="url" required /></label>
          <label class="auth-field">客户端标识<input v-model.trim="draft.oidc.clientId" required /></label>
          <label class="auth-field">客户端密钥文件引用<input v-model.trim="draft.oidc.secretRef" autocomplete="off" /></label>
          <label class="auth-field">Scope<input v-model.trim="draft.oidc.scopes" required /></label>
          <label class="auth-field">超时（毫秒）<input v-model.number="draft.oidc.timeoutMillis" type="number" min="100" max="5000" required /></label>
        </template>
            </div>
            <details v-if="draft.protocol === 'SESSION_TOKEN'" class="auth-advanced">
              <summary>高级协议设置</summary>
              <div class="auth-form-grid">
          <label class="auth-field">预期签发方<input v-model.trim="draft.issuer" :required="!!draft.sessionToken.issuerPath" /></label>
          <label class="auth-field">预期受众<input v-model.trim="draft.audience" :required="!!draft.sessionToken.audiencePath" /></label>
          <label class="auth-field">会话有效标记路径（可选）<input v-model.trim="draft.sessionToken.activePath" /></label>
          <label class="auth-field">签发方字段路径（可选）<input v-model.trim="draft.sessionToken.issuerPath" /></label>
          <label class="auth-field">受众字段路径（可选）<input v-model.trim="draft.sessionToken.audiencePath" /></label>
          <label class="auth-field">上游过期时间路径（Unix 秒，可选）<input v-model.trim="draft.sessionToken.expiresAtPath" /></label>
          <label class="auth-field">请求超时（毫秒）<input v-model.number="draft.sessionToken.timeoutMillis" type="number" min="100" max="5000" required /></label>
          <label class="auth-field">本地会话有效期（秒）<input v-model.number="draft.sessionToken.localSessionSeconds" type="number" min="30" max="300" required /></label>
              </div>
            </details>
          </section>
          <section class="auth-card">
            <header class="auth-card-heading">
              <div>
                <h3>身份与准入</h3>
                <p>身份字段填对方返回的稳定用户 ID 路径，用来绑定本地账号。AI 准入字段决定能否登录，登录后的权限由本地账号决定。</p>
              </div>
            </header>
            <div class="auth-form-grid">
        <label class="auth-field">身份字段路径<input v-model.trim="draft.identityPath" required /></label>
        <label class="auth-field">AI 准入字段路径<input v-model.trim="draft.admissionPath" required /></label>
        <label class="auth-field auth-field-wide">未绑定用户
          <select v-model="draft.autoProvision">
            <option :value="false">管理员预先绑定</option>
            <option :value="true">自动创建本地用户</option>
          </select>
        </label>
            </div>
            <details class="auth-advanced">
              <summary>本地资料同步</summary>
              <div class="auth-form-grid">
        <label class="auth-field">姓名字段路径<input v-model.trim="draft.displayNamePath" /></label>
        <label class="auth-field">邮箱字段路径<input v-model.trim="draft.emailPath" /></label>
        <label class="auth-checkbox auth-field-wide"><input v-model="draft.syncProfile" type="checkbox" />同步本地姓名与邮箱</label>
              </div>
            </details>
          </section>
          <div class="auth-actions auth-editor-actions">
            <button type="button" class="auth-button" :disabled="busy" @click="closeEditor">取消</button>
            <button type="submit" class="auth-button auth-button-primary" :disabled="busy || !tenantId || !draftChanged">保存草稿</button>
          </div>
        </form>

        <template v-if="provider && editorSection === 'verification'">
          <section class="auth-card">
            <header class="auth-card-heading">
              <div><h3>验证草稿</h3><p>当前测试版本 V{{ provider.revision }}</p></div>
              <span class="auth-badge" :data-tone="provider.testPassed == null ? 'neutral' : provider.testPassed ? 'success' : 'danger'">
                {{ provider.testPassed == null ? '未验证' : provider.testPassed ? '验证通过' : '验证失败' }}
              </span>
            </header>
            <div class="auth-card-body auth-flow">
              <p v-if="draftChanged" class="auth-feedback" data-tone="warning">表单有未保存的更改。测试将使用已保存的草稿。</p>
              <div class="auth-actions">
                <button type="button" class="auth-button" :disabled="busy" @click="run(testConnection)">测试端点连通性</button>
                <span v-if="connection" class="auth-muted" role="status">{{ connection.message }}</span>
              </div>
              <form class="auth-inline-form" @submit.prevent="run(test)">
                <label v-if="provider.draft.protocol !== 'OIDC'" class="auth-field">
                  测试凭证<input v-model.trim="credential" type="password" autocomplete="off" maxlength="8192" required />
                </label>
                <button class="auth-button" :disabled="busy">{{ provider.draft.protocol === 'OIDC' ? '在浏览器中验证' : '验证凭证' }}</button>
              </form>
              <p v-if="testResult" class="auth-feedback" :data-tone="testResult.passed ? 'success' : 'danger'" role="status">
                {{ testResult.message }}<span v-if="testResult.externalUserId"> · {{ testResult.externalUserId }}</span>
                <span v-if="testResult.displayName"> · {{ testResult.displayName }}</span>
                <span v-if="testResult.email"> · {{ testResult.email }}</span>
              </p>
            </div>
          </section>
          <section class="auth-card">
            <header class="auth-card-heading">
              <div><h3>发布与启停</h3><p>{{ provider.activeRevision == null ? '此认证源尚未发布。' : '当前生效版本 V' + provider.activeRevision }}</p></div>
              <div class="auth-actions">
                <button class="auth-button" :disabled="busy || provider.activeRevision == null"
                        @click="run(() => activate(!provider.enabled), '认证源状态已更新')">{{ provider.enabled ? '停用并撤销会话' : '启用' }}</button>
                <button class="auth-button auth-button-primary" :disabled="busy || !canPublish" @click="run(publish, '认证源已发布并启用')">发布草稿</button>
              </div>
            </header>
          </section>
        </template>

        <section v-if="provider && editorSection === 'history'" class="auth-card">
          <header class="auth-card-heading"><h3>历史版本</h3></header>
          <div v-if="versions.length" class="auth-card-body auth-flow">
            <label class="auth-field auth-short-field">查看版本
              <select v-model="historyRevision">
                <option :value="null">请选择历史版本</option>
                <option v-for="version in versions" :key="version.revision" :value="version.revision">
                  V{{ version.revision }} · {{ new Date(version.publishedAt * 1000).toLocaleString() }}
                </option>
              </select>
            </label>
            <template v-if="selectedVersion">
              <pre class="auth-version-config">{{ JSON.stringify(selectedVersion.config, null, 2) }}</pre>
              <div class="auth-actions">
                <button class="auth-button" :disabled="busy || historyRevision === provider.activeRevision"
                        @click="run(() => activate(provider.enabled, historyRevision), '已切换生效版本')">回滚到该版本</button>
              </div>
            </template>
          </div>
          <p v-else class="auth-empty">暂无已发布版本。</p>
        </section>
      </section>

      <form v-if="section === 'policy' && policy" class="auth-card" @submit.prevent="run(savePolicy, '登录策略已生效')">
        <header class="auth-card-heading"><div><h2>登录策略</h2><p>为平台选择登录模式和默认认证源。保存后即时生效。</p></div></header>
        <div class="auth-form-grid">
          <label class="auth-field">登录模式
            <select v-model="policy.mode" @change="policy.localAllowed = policy.mode !== 'EXTERNAL'">
              <option v-for="(label, mode) in policyLabels" :key="mode" :value="mode">{{ label }}</option>
            </select>
          </label>
          <label class="auth-field">默认认证源
            <select v-model="policy.defaultProvider">
              <option :value="null">无</option>
              <option v-for="item in settings.providers.filter(source => source.enabled)" :key="item.code" :value="item.code">
                {{ item.draft.name }}（{{ item.code }}）
              </option>
            </select>
          </label>
          <label class="auth-field auth-field-wide">登录后路径<input v-model.trim="policy.landingPath" required placeholder="/#/w/permissions/systemAuth" /></label>
          <label v-if="policy.mode === 'MIXED'" class="auth-checkbox auth-field-wide">
            <input v-model="policy.localAllowed" type="checkbox" />允许本地密码登录
          </label>
        </div>
        <div class="auth-actions auth-card-footer"><button class="auth-button auth-button-primary" :disabled="busy">保存登录策略</button></div>
      </form>

      <template v-if="section === 'audit' && settings">
        <section v-if="health" class="auth-card">
          <header class="auth-card-heading">
            <div><h2>认证监控</h2><p>最近 {{ health.windowMinutes }} 分钟</p></div>
            <button type="button" class="auth-button" :disabled="busy" @click="run(refreshAudit)"><RotateCw :size="15" aria-hidden="true" />刷新</button>
          </header>
          <dl class="auth-metrics">
            <div><dt>成功</dt><dd>{{ health.successes }}</dd></div>
            <div><dt>拒绝</dt><dd>{{ health.rejections }}</dd></div>
            <div><dt>服务异常</dt><dd :class="{ 'auth-danger-text': health.unavailable }">{{ health.unavailable }}</dd></div>
          </dl>
        </section>
        <section class="auth-card">
          <header class="auth-card-heading">
            <h2>配置与绑定记录</h2>
            <a class="auth-button" href="#/w/permissions/systemLogins">查看用户登录审计</a>
          </header>
          <div v-if="events.length" class="auth-table-scroll">
            <table class="auth-table">
              <thead><tr><th>时间</th><th>操作人</th><th>操作</th><th>对象</th><th>结果</th></tr></thead>
              <tbody><tr v-for="event in events" :key="event.id">
                <td>{{ new Date(event.createdAt).toLocaleString() }}</td><td>{{ event.actorName }}</td>
                <td>{{ auditLabels[event.actionName] || event.actionName }}</td><td>{{ event.resourceId }}</td>
                <td><span class="auth-badge" :data-tone="event.result === 'success' ? 'success' : 'danger'">{{ event.result === 'success' ? '成功' : '失败' }}</span></td>
              </tr></tbody>
            </table>
          </div>
          <p v-else class="auth-empty">{{ busy ? '正在加载记录…' : '暂无配置或绑定记录' }}</p>
        </section>
      </template>
    </div>
    <AppConfirmDialog v-if="confirmation" v-bind="confirmation"
      @confirm="settleConfirmation(true)" @cancel="settleConfirmation(false)" />
  </section>
</template>

<script src="../js/views/SystemAuthView.js"></script>
