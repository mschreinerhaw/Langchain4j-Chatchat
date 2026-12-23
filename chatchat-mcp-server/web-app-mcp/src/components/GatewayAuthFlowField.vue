<template>
  <div class="gateway-auth-flow w-100">
    <div class="gateway-auth-settings">
      <div class="gateway-setting"><el-form-item label="刷新周期（秒）"><el-input-number v-model="policy.ttlSeconds" :min="0" :max="31536000" :precision="0" :disabled="disabled" @change="ttlChanged" /></el-form-item></div>
      <div class="gateway-setting"><el-form-item label="到期更新方式"><el-select :model-value="flow.refreshSteps.length > 0" :disabled="disabled || !policy.ttlSeconds" @change="changeRefresh"><el-option label="重新执行认证流程" :value="false" /><el-option label="执行独立刷新流程" :value="true" /></el-select></el-form-item></div>
      <div class="gateway-setting"><el-form-item label="认证失效（401 / 403）"><el-checkbox v-model="policy.retry" :disabled="disabled">重新认证并重试一次</el-checkbox></el-form-item></div>
    </div>
    <p class="small text-secondary">周期为 0 时每次认证。请仅对可安全重复执行的接口开启重试。</p>
    <details class="mb-3" :open="(flow.invalidResponses || []).length > 0">
      <summary>会话高级配置</summary>
      <el-form-item label="会话共享标识（可选）">
        <el-input v-model="flow.cacheScope" :disabled="disabled" placeholder="相同标识、网关主机及认证策略共享会话" />
      </el-form-item>
      <p class="small text-secondary mb-2">HTTP 401、403 自动识别。其他响应可通过 JSON 字段及匹配值配置。</p>
      <div v-for="(rule,index) in flow.invalidResponses || []" :key="index" class="gateway-invalidation-grid">
        <el-input v-model="rule.field" :disabled="disabled" placeholder="JSON 字段路径" />
        <el-select v-model="rule.values" multiple filterable allow-create default-first-option :disabled="disabled" placeholder="匹配值，回车确认" />
        <el-button text :disabled="disabled" @click="flow.invalidResponses.splice(index,1)">删除</el-button>
      </div>
      <el-button size="small" plain :disabled="disabled" @click="addInvalidation">新增失效条件</el-button>
    </details>
    <div class="gateway-flow-panel">
      <el-button v-if="gatewayDraft && activeFlow === 'steps'" class="gateway-test-auth"
        size="small" type="primary" plain native-type="button" :disabled="disabled"
        :loading="testing" title="使用当前配置重新认证，不保存、不调用业务接口" @click="testAuthentication">
        测试认证
      </el-button>
      <el-tabs v-model="activeFlow" class="gateway-flow-tabs">
        <el-tab-pane v-for="group in groups.filter(g => g.key === 'steps' || flow.refreshSteps.length)" :key="group.key" :label="group.label" :name="group.key">
          <el-alert v-if="group.key === 'steps' && testResult" class="mb-2" show-icon
            :type="testResult.success ? 'success' : 'error'" :title="testResult.message" @close="testResult = null" />
          <div class="gateway-step-toolbar">
            <div class="gateway-step-list" aria-label="认证步骤">
              <button v-for="(step,index) in flow[group.key]" :key="index" type="button" class="gateway-step-chip"
                :class="{ active: selected[group.key] === index }" @click="selected[group.key] = index">
                <span>步骤 {{ index + 1 }}</span><span class="gateway-step-method">{{ step.method }}</span>
              </button>
            </div>
            <div class="gateway-step-actions">
              <el-button size="small" plain :disabled="disabled" @click="addStep(group.key)">＋ 新增步骤</el-button>
              <el-button-group>
              <el-button size="small" :disabled="disabled || selected[group.key] === 0" @click="move(group.key, selected[group.key], -1)">上移</el-button>
              <el-button size="small" :disabled="disabled || selected[group.key] >= flow[group.key].length - 1" @click="move(group.key, selected[group.key], 1)">下移</el-button>
              <el-button size="small" :disabled="disabled || flow[group.key].length === 1" @click="removeStep(group.key)">删除</el-button>
              </el-button-group>
            </div>
          </div>
          <GatewayAuthStepEditor v-for="(step,index) in flow[group.key]" v-show="selected[group.key] === index"
            :key="stepKey(step)" :step="step" :disabled="disabled" />
        </el-tab-pane>
      </el-tabs>
    </div>
    <section class="gateway-binding-panel">
      <div class="d-flex align-items-center justify-content-between mb-2"><strong>业务请求凭据写入</strong><el-button :disabled="disabled" @click="flow.bindings.push(newBinding())">新增写入规则</el-button></div>
      <div class="gateway-binding-grid gateway-kv-heading"><span>写入位置</span><span>字段名</span><span>变量表达式</span><span></span></div>
      <div v-for="(binding,i) in flow.bindings" :key="i" class="gateway-binding-grid">
        <div><el-select v-model="binding.target" :disabled="disabled"><el-option label="请求头" value="header" /><el-option label="JSON 请求体" value="body" /></el-select></div>
        <div><el-input v-model="binding.name" :disabled="disabled" placeholder="字段名" /></div>
        <div><el-input v-model="binding.value" :disabled="disabled" placeholder="变量表达式，例如 Bearer {{accessToken}}" /></div>
        <div><el-button text :disabled="disabled || flow.bindings.length === 1" @click="flow.bindings.splice(i,1)">删除</el-button></div>
      </div>
      <p v-pre class="small text-secondary">步骤按顺序执行。使用 {{变量名}} 引用已提取变量，使用 {{secret.NAME}} 引用服务器凭据。认证地址可以是同源路径或固定完整 URL。配置按明文保存，请使用凭据引用。</p>
    </section>
  </div>
</template>
<script src="../scripts/components/GatewayAuthFlowField.js"></script>

<style src="../styles/gateway-auth-flow.css"></style>
