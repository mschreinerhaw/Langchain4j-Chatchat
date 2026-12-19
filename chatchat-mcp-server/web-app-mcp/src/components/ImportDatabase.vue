<template>
  <el-form-item label="数据库 / 模式" required>
    <el-select :model-value="modelValue" filterable :loading="loading" :disabled="!assetId || loading"
      :placeholder="assetId ? '请选择数据库或模式' : '请先选择数据库资产'"
      no-data-text="未找到可用数据库，请核对资产范围及连接权限" @update:model-value="$emit('update:modelValue',$event)">
      <el-option v-for="name in names" :key="name" :value="name" :label="name" />
    </el-select>
    <el-button v-if="assetId && !loading && !names.length" link type="primary" @click="load">重新加载数据库</el-button>
  </el-form-item>
</template>
<script src="../scripts/components/ImportDatabase.js"></script>
