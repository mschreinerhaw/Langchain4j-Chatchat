<template>
  <div class="gateway-key-values">
    <template v-if="rawMode">
      <el-alert type="warning" :closable="false" title="当前参数无法转换为键值表，请修正 JSON 对象。" />
      <el-input :model-value="modelValue" type="textarea" :rows="4" :disabled="disabled" @update:model-value="$emit('update:modelValue', $event)" />
    </template>
    <template v-else>
      <div class="gateway-kv-grid gateway-kv-heading"><span>键</span><span>值</span><span></span></div>
      <div v-for="(row, index) in rows" :key="index" class="gateway-kv-grid">
        <el-input v-model="row.key" placeholder="参数名" :disabled="disabled" @input="publish" />
        <el-input :model-value="displayValue(row.value)" placeholder="参数值" :disabled="disabled" @update:model-value="changeValue(row, $event)" />
        <el-button text :disabled="disabled" @click="remove(index)">删除</el-button>
      </div>
      <p v-if="error" class="text-danger small mb-1">{{ error }}</p>
      <el-button size="small" plain :disabled="disabled" @click="add">新增参数</el-button>
    </template>
  </div>
</template>
<script src="../scripts/components/GatewayKeyValueField.js"></script>
