<template>
  <div class="gateway-step-editor">
    <div class="gateway-request-line">
      <el-select v-model="step.method" :disabled="disabled" aria-label="请求方法" @change="changeMethod">
        <el-option v-for="method in methods" :key="method" :label="method" :value="method" />
      </el-select>
      <el-input v-model="step.path" :disabled="disabled" aria-label="认证接口地址" placeholder="/auth/login 或 https://auth.example.com/token" />
    </div>
    <el-tabs v-model="tab" class="gateway-request-tabs">
      <el-tab-pane label="Params" name="query">
        <GatewayKeyValueField v-model="step.query" :disabled="disabled" />
      </el-tab-pane>
      <el-tab-pane label="Headers" name="headers">
        <GatewayKeyValueField v-model="step.headers" :disabled="disabled" />
      </el-tab-pane>
      <el-tab-pane v-if="step.method !== 'GET'" label="Body" name="body">
        <el-radio-group :model-value="bodyMode" :disabled="disabled" size="small" @change="changeBodyMode">
          <el-radio-button value="none">none</el-radio-button>
          <el-radio-button value="json">JSON</el-radio-button>
          <el-radio-button value="form">x-www-form-urlencoded</el-radio-button>
        </el-radio-group>
        <el-input v-if="bodyMode === 'json'" v-model="step.body" class="gateway-json-body" type="textarea" :rows="5" :disabled="disabled" placeholder="{}" />
        <GatewayKeyValueField v-else-if="bodyMode === 'form'" v-model="step.body" :disabled="disabled" />
      </el-tab-pane>
      <el-tab-pane label="响应变量" name="outputs">
        <div class="gateway-output-grid gateway-kv-heading"><span>变量名</span><span>来源</span><span>提取路径</span><span></span></div>
        <div v-for="(output,i) in step.outputs" :key="i" class="gateway-output-grid">
          <el-input v-model="output.name" placeholder="变量名称" :disabled="disabled" />
          <el-select v-model="output.source" :disabled="disabled"><el-option label="JSON 响应体" value="json" /><el-option label="响应头" value="header" /></el-select>
          <el-input v-model="output.field" placeholder="字段路径或响应头名称" :disabled="disabled" />
          <el-button text :disabled="disabled" @click="step.outputs.splice(i,1)">删除</el-button>
        </div>
        <el-button size="small" plain :disabled="disabled" @click="step.outputs.push({ name: '', source: 'json', field: '' })">新增变量</el-button>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>
<script src="../scripts/components/GatewayAuthStepEditor.js"></script>
