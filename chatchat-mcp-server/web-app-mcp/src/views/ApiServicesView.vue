<template>
  <CategoryCardPager
    v-if="activeTab === 'services'"
    :cards="categoryCards"
    :selected-key="selectedCategory"
    aria-label="API 业务分类"
    @select="selectCategory"
  />
  <el-tabs v-model="activeTab" class="workspace-tabs">
    <el-tab-pane label="模板目录" name="services">
      <CrudCatalog
        ref="catalog"
        title="API 模板"
        create-label="新建 API 模板"
        subtitle="按业务分类检索并分页查看。已启用且获得角色授权的模板，可纳入动态 MCP 查询工具的子模板集合。"
        search-placeholder="搜索工具名称、显示名称、描述或分组"
        :columns="columns"
        :form-fields="formFields"
        :defaults="defaults"
        :list-filters="enabledListFilters"
        :searchable-fields="searchableFields"
        :list-action="listServices"
        :save-action="api.save"
        :remove-action="api.remove"
        :batch-remove="api.batchRemove"
        :toggle-action="api.setEnabled"
        :test-action="testService"
        :rebuild-action="api.rebuildIndex"
        rebuild-label="重建索引"
        form-subtitle="选择网关并填写调用参数，保存后在列表中测试。"
        @notify="$emit('notify', $event)"
        @error="$emit('error', $event)"
        @result="$emit('result', $event)"
      />
    </el-tab-pane>

    <el-tab-pane v-if="marketAdmin" label="API 市场" name="market">
      <ExternalApiMarket v-if="activeTab === 'market'" :initial-source="marketSource"
        @source="marketSource = $event" @import="activeTab = 'imports'"
        @error="$emit('error', $event)" @registered="refreshAfterRegistration" @test="testMarketService" />
    </el-tab-pane>
    <el-tab-pane v-if="marketAdmin" label="API 批量导入" name="imports">
      <ExternalApiMarket v-if="activeTab === 'imports'" importing :initial-source="marketSource"
        @source="marketSource = $event" @market="activeTab = 'market'" @error="$emit('error', $event)" />
    </el-tab-pane>
  </el-tabs>
  <ApiTestParameterDialog ref="apiTestParameterDialog" />
</template>

<script src="../scripts/views/ApiServicesView.js"></script>
