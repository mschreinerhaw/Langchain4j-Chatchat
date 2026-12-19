<template>
  <section class="workspace-panel api-publishing-guide">
    <header class="panel-heading"
      ><div
        ><h2>API 能力模板</h2
        ><p>在此维护 API 子模板，再到 MCP 工具发布中创建可查询这些子模板的工具。</p></div
      ><el-button type="primary" @click="createApiTemplate">新建 API 模板</el-button></header
    >
    <ol
      ><li><strong>1 · 维护模板</strong><span>选择网关资产，填写名称、Skills 描述与请求参数。</span></li
      ><li><strong>2 · 测试并启用</strong><span>在下方列表测试接口，确认结果后启用模板。</span></li
      ><li
        ><strong>3 · 发布模板查询工具</strong
        ><span>新建 MCP 工具 → 选择父级执行能力与角色 → 勾选子模板集合 → 校验、测试与发布。</span></li
      ></ol
    >
  </section>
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

    <el-tab-pane v-if="marketAdmin" label="外部 API 市场" name="external" lazy>
      <ExternalApiMarket @error="$emit('error', $event)" @registered="refreshAfterRegistration" />
    </el-tab-pane>
    <el-tab-pane v-if="marketAdmin" label="LiveData 兼容管理" name="livedata">
      <section class="workspace-panel">
        <header class="panel-heading">
          <div>
            <h2>LiveData 导入</h2>
            <p>保留既有 LiveData 网关接入。新来源请在外部 API 市场配置，批量注册的模板默认停用。</p>
          </div>
          <div class="panel-actions">
            <el-button plain :disabled="busy" :loading="busy" @click="syncLivedataParameters">
              同步已注册参数
            </el-button>
            <el-button plain :disabled="busy" :loading="busy" @click="loadLivedata"
              >加载 API</el-button
            >
            <el-button
              type="primary"
              :disabled="busy || !selectedLivedata.size"
              :loading="busy"
              @click="registerSelected"
            >
              注册选中
            </el-button>
          </div>
        </header>

        <div class="split-toolbar">
          <el-input
            v-model.trim="livedataKeyword"
            class="search-input"
            clearable
            placeholder="搜索 API 名称、工具名、服务或 namespace"
          />
          <el-select v-model="livedataStatus" clearable placeholder="全部状态">
            <el-option label="已注册" value="registered" />
            <el-option label="可注册" value="available" />
            <el-option label="不可注册" value="unavailable" />
          </el-select>

        </div>

        <el-table
          class="settings-table"
          :data="paginatedLivedata"
          border
          stripe
          empty-text="暂无 LiveData API"
        >
          <el-table-column label="" width="54" align="center">
            <template #header>
              <el-checkbox
                aria-label="选择本页可注册 API"
                title="选择本页"
                :model-value="isCurrentLivedataPageSelected"
                :indeterminate="isCurrentLivedataPageIndeterminate"
                :disabled="busy || !currentLivedataPageSelectableIds.length"
                @change="toggleCurrentLivedataPage"
              />
            </template>
            <template #default="{ row }">
              <el-checkbox
                :model-value="selectedLivedata.has(row.id)"
                :disabled="busy || !row.canRegister"
                @change="toggleLivedata(row.id)"
              />
            </template>
          </el-table-column>
          <el-table-column label="API" min-width="180">
            <template #default="{ row }">{{ row.name || row.title || "-" }}</template>
          </el-table-column>
          <el-table-column label="工具名称" min-width="180">
            <template #default="{ row }"
              ><code>{{ row.toolName || "-" }}</code></template
            >
          </el-table-column>
          <el-table-column label="服务" min-width="160">
            <template #default="{ row }">{{ row.serviceName || row.namespace || "-" }}</template>
          </el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }">
              <el-tag
                :type="row.registered ? 'success' : row.canRegister ? 'info' : 'danger'"
                effect="light"
                :title="row.error || ''"
              >
                {{ row.registered ? "已注册" : row.canRegister ? "可注册" : "不可注册" }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="version" label="版本" width="120" />
          <el-table-column label="操作" width="110" fixed="right">
            <template #default="{ row }">
              <el-button
                link
                type="primary"
                :disabled="busy || !row.canRegister"
                @click="testLivedata(row)"
              >
                请求测试
              </el-button>
            </template>
          </el-table-column>
        </el-table>
        <footer v-if="livedataApis.length" class="pagination-row">
          <span>
            共 {{ filteredLivedata.length }} 个 API，已选择 {{ selectedLivedata.size }} 个
          </span>
          <el-pagination
            v-model:current-page="livedataPage"
            v-model:page-size="livedataPageSize"
            :page-sizes="[10, 20, 50, 100]"
            :total="filteredLivedata.length"
            layout="sizes, prev, pager, next, jumper"
            background
            @size-change="changeLivedataPageSize"
          />
        </footer>
      </section>

      <el-dialog
        v-model="livedataDatasourceDialogOpen"
        title="选择 LiveData 数据源和网关"
        width="680px"
      >
        <p class="form-dialog-subtitle">
          从数据资产中心选择已维护并启用的数据库资产和 API
          网关资产。网关地址取自所选网关资产，确认后保存绑定关系并加载可注册的 API。
        </p>
        <el-form label-position="top">
          <el-form-item label="数据库资产" required>
            <el-select
              v-model="selectedLivedataDatasourceId"
              class="w-100"
              filterable
              placeholder="请选择 LiveData 数据库资产"
              :loading="busy"
            >
              <el-option
                v-for="option in livedataDatasourceOptions"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="API 网关资产" required>
            <el-select
              v-model="selectedLivedataGatewayId"
              class="w-100"
              filterable
              placeholder="请选择 LiveData API 网关资产"
              :loading="busy"
            >
              <el-option
                v-for="option in livedataGatewayOptions"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
        </el-form>
        <el-empty
          v-if="!busy && !livedataDatasourceOptions.length"
          description="暂无已启用的数据库资产，请先到数据资产中心维护并启用 LiveData 数据源"
          :image-size="72"
        />
        <el-empty
          v-else-if="!busy && !livedataGatewayOptions.length"
          description="暂无已启用的 API 网关资产，请先到数据资产中心维护并启用 LiveData 网关"
          :image-size="72"
        />
        <template #footer>
          <el-button :disabled="busy" @click="livedataDatasourceDialogOpen = false">取消</el-button>
          <el-button
            type="primary"
            :loading="busy"
            :disabled="busy || !selectedLivedataDatasourceId || !selectedLivedataGatewayId"
            @click="confirmLivedataDatasource"
          >
            确认并加载
          </el-button>
        </template>
      </el-dialog>
    </el-tab-pane>
  </el-tabs>
  <ApiTestParameterDialog ref="apiTestParameterDialog" />
</template>

<script src="../scripts/views/ApiServicesView.js"></script>
<style scoped src="../styles/views/api-services.css"></style>
