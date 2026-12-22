<template>
  <div class="w-100">
    <div class="row g-3">
      <div class="col-md-4"><el-form-item label="刷新周期（秒）"><el-input-number v-model="policy.ttlSeconds" :min="0" :max="31536000" :precision="0" :disabled="disabled" @change="ttlChanged" /></el-form-item></div>
      <div class="col-md-4"><el-form-item label="到期更新方式"><el-select :model-value="flow.refreshSteps.length > 0" :disabled="disabled || !policy.ttlSeconds" @change="changeRefresh"><el-option label="重新执行认证流程" :value="false" /><el-option label="执行独立刷新流程" :value="true" /></el-select></el-form-item></div>
      <div class="col-md-4"><el-form-item label="认证失效（401 / 403）"><el-checkbox v-model="policy.retry" :disabled="disabled">重新认证并重试一次</el-checkbox></el-form-item></div>
    </div>
    <p class="small text-secondary">周期为 0 时每次认证。请仅对可安全重复执行的接口开启重试。</p>
    <template v-for="group in groups" :key="group.key">
      <section v-if="group.key === 'steps' || flow.refreshSteps.length" class="border-top pt-3 mb-3">
        <div class="d-flex align-items-center justify-content-between mb-2">
          <strong>{{ group.label }}</strong>
          <el-button :disabled="disabled" @click="addStep(group.key)">新增步骤</el-button>
        </div>
        <div v-for="(step, index) in flow[group.key]" :key="index" class="border rounded p-3 mb-2">
          <div class="d-flex align-items-center justify-content-between mb-3">
            <strong>步骤 {{ index + 1 }}</strong>
            <el-button-group>
              <el-button :disabled="disabled || index === 0" @click="move(group.key, index, -1)">上移</el-button>
              <el-button :disabled="disabled || index === flow[group.key].length - 1" @click="move(group.key, index, 1)">下移</el-button>
              <el-button :disabled="disabled || flow[group.key].length === 1" @click="flow[group.key].splice(index, 1)">删除</el-button>
            </el-button-group>
          </div>
          <div class="row gx-3">
            <div class="col-md-3"><el-form-item label="请求方法"><el-select v-model="step.method" :disabled="disabled" @change="methodChanged(step)"><el-option v-for="method in methods" :key="method" :label="method" :value="method" /></el-select></el-form-item></div>
            <div class="col-md-9"><el-form-item label="认证接口地址"><el-input v-model="step.path" :disabled="disabled" placeholder="/auth/login 或 https://auth.example.com/token" /></el-form-item></div>
            <div class="col-md-6"><el-form-item label="Query 参数 JSON"><el-input v-model="step.query" type="textarea" :rows="3" :disabled="disabled" /></el-form-item></div>
            <div class="col-md-6"><el-form-item label="请求头 JSON"><el-input v-model="step.headers" type="textarea" :rows="3" :disabled="disabled" /></el-form-item></div>
            <div v-if="step.method !== 'GET'" class="col-md-6"><el-form-item label="请求体编码"><el-select v-model="step.encoding" :disabled="disabled"><el-option label="JSON" value="json" /><el-option label="表单 URL 编码" value="form" /></el-select></el-form-item><el-form-item label="请求体参数（JSON 对象）"><el-input v-model="step.body" type="textarea" :rows="3" :disabled="disabled" /></el-form-item></div>
          </div>
          <div class="d-flex align-items-center justify-content-between mb-2"><span>响应变量</span><el-button size="small" :disabled="disabled" @click="step.outputs.push(newOutput())">新增变量</el-button></div>
          <div v-for="(output, i) in step.outputs" :key="i" class="row g-2 align-items-center mb-2">
            <div class="col-md-3"><el-input v-model="output.name" :disabled="disabled" placeholder="变量名称" /></div>
            <div class="col-md-3"><el-select v-model="output.source" :disabled="disabled"><el-option label="JSON 响应体" value="json" /><el-option label="响应头" value="header" /></el-select></div>
            <div class="col-md-5"><el-input v-model="output.field" :disabled="disabled" placeholder="响应字段路径或响应头名称" /></div>
            <div class="col-md-1"><el-button text :disabled="disabled" @click="step.outputs.splice(i, 1)">删除</el-button></div>
          </div>
        </div>
      </section>
    </template>
    <section class="border-top pt-3">
      <div class="d-flex align-items-center justify-content-between mb-2"><strong>业务请求凭据写入</strong><el-button :disabled="disabled" @click="flow.bindings.push(newBinding())">新增写入规则</el-button></div>
      <div v-for="(binding,i) in flow.bindings" :key="i" class="row g-2 align-items-center mb-2">
        <div class="col-md-3"><el-select v-model="binding.target" :disabled="disabled"><el-option label="请求头" value="header" /><el-option label="JSON 请求体" value="body" /></el-select></div>
        <div class="col-md-3"><el-input v-model="binding.name" :disabled="disabled" placeholder="字段名" /></div>
        <div class="col-md-5"><el-input v-model="binding.value" :disabled="disabled" placeholder="变量表达式，例如 Bearer {{accessToken}}" /></div>
        <div class="col-md-1"><el-button text :disabled="disabled || flow.bindings.length === 1" @click="flow.bindings.splice(i,1)">删除</el-button></div>
      </div>
      <p v-pre class="small text-secondary">步骤按顺序执行。使用 {{变量名}} 引用已提取变量，使用 {{secret.NAME}} 引用服务器凭据。认证地址可以是同源路径或固定完整 URL。配置按明文保存，请使用凭据引用。</p>
    </section>
  </div>
</template>
<script src="../scripts/components/GatewayAuthFlowField.js"></script>
