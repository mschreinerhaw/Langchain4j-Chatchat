<template>
  <div class="w-100">
    <el-switch :model-value="!!policy" :disabled="disabled" active-text="启用动态认证" @change="toggle" />
    <div v-if="policy" class="mt-2 p-3 border rounded">
      <GatewayAuthFlowField v-if="policy.flow" :policy="policy" :disabled="disabled" :gateway-draft="gatewayDraft" />
      <fieldset v-else :disabled="disabled" class="el-form el-form--label-top">
        <div class="d-flex justify-content-end mb-2"><el-button :disabled="disabled" @click="upgradeFlow">转换为多步骤认证</el-button></div>
        <div class="row g-3">
          <div class="col-md-4">
            <el-form-item label="写入位置">
              <el-select v-model="policy.target">
                <el-option label="请求头" value="header" />
                <el-option label="JSON 请求体顶层字段" value="body" />
              </el-select>
            </el-form-item>
          </div>
          <div class="col-md-4"><el-form-item label="字段名"><el-input v-model="policy.name" /></el-form-item></div>
          <div class="col-md-4"><el-form-item label="值前缀（可选，保留空格）"><el-input v-model="policy.prefix" placeholder="例如 Bearer 加空格" /></el-form-item></div>
          <div class="col-md-4"><el-form-item label="刷新周期（秒）">
            <el-input-number v-model="policy.ttlSeconds" :min="0" :max="31536000" :precision="0" @change="resetRefresh" />
          </el-form-item></div>
          <div class="col-md-4"><el-form-item label="到期更新方式">
            <el-select :model-value="!!policy.refresh" :disabled="!policy.ttlSeconds" @change="changeRefresh">
              <el-option label="重新获取" :value="false" />
              <el-option label="独立刷新接口" :value="true" />
            </el-select>
          </el-form-item></div>
          <div class="col-md-4"><el-form-item label="收到 401 或 403">
            <el-checkbox v-model="policy.retry">重新获取并重试一次</el-checkbox>
          </el-form-item></div>
        </div>
        <p class="small text-secondary">0 表示每次获取。到期后在下次请求时更新。写入会覆盖同名字段。仅在请求可安全重复时启用重试。</p>
        <template v-for="key in ['login', 'refresh']" :key="key">
          <section v-if="policy[key]" class="border-top pt-3">
            <strong>{{ key === 'login' ? '获取会话' : '刷新会话' }}</strong>
            <div class="row gx-3 mt-2">
              <div class="col-md-3"><el-form-item label="请求方法">
                <el-select v-model="policy[key].method" @change="clearBody(key)">
                  <el-option label="POST" value="POST" /><el-option label="GET" value="GET" />
                </el-select>
              </el-form-item></div>
              <div class="col-md-9"><el-form-item label="接口路径（与网关同源）">
                <el-input v-model="policy[key].path" placeholder="/auth/login" />
              </el-form-item></div>
              <div :class="policy[key].method === 'POST' ? 'col-md-6' : 'col-12'"><el-form-item label="请求头 JSON">
                <el-input v-model="policy[key].headers" type="textarea" :rows="3" />
              </el-form-item></div>
              <div v-if="policy[key].method === 'POST'" class="col-md-6"><el-form-item label="请求体 JSON">
                <el-input v-model="policy[key].body" type="textarea" :rows="3" />
              </el-form-item></div>
              <div class="col-md-4"><el-form-item label="从哪里提取">
                <el-select v-model="policy[key].source">
                  <el-option label="JSON 响应体" value="json" /><el-option label="响应头" value="header" />
                </el-select>
              </el-form-item></div>
              <div class="col-md-8"><el-form-item :label="policy[key].source === 'json' ? '字段路径，例如 data.sessionId' : '响应头名称'">
                <el-input v-model="policy[key].field" />
              </el-form-item></div>
            </div>
          </section>
        </template>
        <div v-pre class="small text-secondary">配置按明文保存。密码等敏感值请使用服务端引用 {{secret.NAME}}。刷新接口可用 {{sessionId}} 引用当前会话。</div>
      </fieldset>
    </div>
  </div>
</template>
<script src="../scripts/components/GatewaySessionField.js"></script>
