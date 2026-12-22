import ExternalApiMarket from '../../components/ExternalApiMarket.vue';
import { getUser } from '../../services/session';
import { skillFields } from '../../utils/skill-contract';
import CrudCatalog from '../../components/CrudCatalog.vue';
import ApiTestParameterDialog from '../../components/ApiTestParameterDialog.vue';
import CategoryCardPager from '../../components/CategoryCardPager.vue';
import { apiServicesApi as api, assetsApi } from '../../services/api';
import { buildTestNotification } from '../../utils/test-result';
import '../../styles/views/database-mcp.css';

const objectSchema = {
  type: 'object',
  properties: {},
  required: [],
  additionalProperties: false
};

export default {
  name: 'ApiServicesView',
  components: { ExternalApiMarket, CrudCatalog, ApiTestParameterDialog, CategoryCardPager },
  emits: ['notify', 'error', 'result'],
  data() {
    return {
      api,
      busy: false,
      activeTab: 'services',
      marketAdmin: getUser().toLowerCase() === 'admin',
      categories: [],
      allServices: [],
      selectedCategory: '',
      gatewayAssets: [],
      marketSource: '',
      defaults: {
        enabled: true,
        cacheEnabled: false,
        cacheTtlSeconds: 300,
        inputSchema: objectSchema,
        outputSchema: objectSchema,
        capabilitySpec: {},
        dependencySpec: {},
        governance: {},
        categoryId: ''
      },
      enabledListFilters: [
        { key: 'gatewayId', label: '网关', placeholder: '全部网关', options: () => this.gatewayOptions.filter(option=>this.isSharedGateway(option.value)) },
        {
          key: 'enabled',
          label: '启用状态',
          placeholder: '全部状态',
          options: boolOptions()
        }
      ],
      searchableFields: ['toolName', 'title', 'description', 'businessGroup', 'businessGroupName', 'urlTemplate'],
      columns: [
        { key: 'toolName', label: '工具名称', type: 'code' },
        { key: 'title', label: '显示名称' },
        { key: 'businessGroupName', label: '业务分类' },
        { key: 'gatewayId', label: '网关资产', formatter: value => this.gatewayAssets.find(asset=>asset.id===value)?.name || '未关联网关' },
        { key: 'urlTemplate', label: '服务路径', formatter: value => value || '-' },
        { key: 'enabled', label: '状态', type: 'badge', formatter: value => value === false ? '停用' : '启用' }
      ]
    };
  },
  computed: {
    formFields() {
      return skillFields('api', [
        {
          key: 'toolName',
          label: '工具名称',
          required: true,
          placeholder: '如 weather_api',
          help: 'API 服务工具名沿用 <业务能力>_api 命名，例如 weather_api、customer_profile_api；只使用小写字母、数字和下划线，保存后避免随意修改。',
          section: 'basic',
          sectionTitle: '基础信息',
          sectionSubtitle: '定义 API 子模板的名称和展示信息。角色获得模板授权后，可将其纳入 MCP 查询工具的可查询集合。'
        },
        {
          key: 'title',
          label: '显示名称',
          required: true,
          placeholder: '如 查询客户画像',
          help: '面向业务用户展示的名称，尽量说明接口能查询或执行的业务能力。',
          section: 'basic'
        },
        {
          key: 'gatewayId',
          label: 'API 网关资产',
          type: 'select',
          required: true,
          span: 'col-12',
          options: form => this.gatewayOptions.filter(option => this.isSharedGateway(option.value) || option.value === form.gatewayId),
          placeholder: '选择已维护并测试通过的 API 网关资产',
          help: '共享网关提供基础地址和认证，接口配置具体服务路径。',
          section: 'basic'
        },
        { key: 'method', label: '请求方法', type: 'select', options: ['GET','POST','PUT','PATCH','DELETE'].map(value=>({value,label:value})), visible: form=>this.isSharedGateway(form.gatewayId) },
        { key: 'urlTemplate', label: '服务路径', required: true, span: 'col-12', placeholder: '/service/your-api', visible: form=>this.isSharedGateway(form.gatewayId) },
        { key: 'headers', label: '接口请求头', type: 'jsonObject', visible: form=>this.isSharedGateway(form.gatewayId) },
        { key: 'bodyTemplate', label: '请求体模板', type: 'textarea', span: 'col-12', rows: 4, visible: form=>this.isSharedGateway(form.gatewayId) && form.method !== 'GET' },
        {
          key: 'description',
          label: '工具描述',
          type: 'textarea',
          span: 'col-12',
          placeholder: '说明接口用途、输入参数含义、返回数据范围和适用场景。',
          help: '描述会参与工具检索，建议包含业务对象、关键词和调用限制。',
          section: 'basic'
        },
        {
          key: 'inputSchema',
          label: '请求参数',
          type: 'jsonSchema',
          defaultValue: objectSchema,
          span: 'col-12',
          namePlaceholder: '如 customerId',
          descriptionPlaceholder: '说明参数格式、来源或枚举范围',
          emptyText: '暂无请求参数。需要模型传参时点击“新增参数”。',
          help: '配置模型调用该 API 服务时需要传入的业务参数；参数名应和网关资产的 URL/Body 占位符保持一致。',
          section: 'request',
          sectionTitle: '请求参数',
          sectionSubtitle: '维护模型需要传入的业务参数，保存时自动生成 JSON Schema。'
        },
      ]);
    },
    gatewayOptions() {
      const options = [];
      this.gatewayAssets.forEach(asset => {
        options.push({
          value: asset.id,
          label: [asset.name || asset.title || asset.toolName || asset.id, asset.environment, asset.method].filter(Boolean).join(' / ')
        });
      });
      return options;
    },
    categoryOptions() {
      return this.categories
        .filter(item => item.enabled !== false)
        .map(item => ({ value: item.id, label: `${item.name} / ${item.code}` }));
    },
    categoryCards() {
      return [
        { id: '', code: '', name: '全部服务', description: '查看全部 API 服务', count: this.allServices.length },
        ...this.categories.filter(item => item.enabled !== false).map(item => ({
          ...item,
          count: this.allServices.filter(service =>
            service.categoryId === item.id || service.businessGroup === item.code).length
        }))
      ];
    },
  },
  mounted() {
    this.loadGatewayAssets();
    this.loadCategories();
  },
  methods: {
    isSharedGateway(id) { return this.gatewayAssets.some(asset=>asset.id===id && asset.sharedGateway); },
    async loadCategories() {
      try {
        this.categories = await api.listCategories() || [];
      } catch (error) {
        this.$emit('error', error);
      }
    },
    async refreshAfterRegistration() {
      try {
        this.$refs.catalog?.replaceItems?.(await this.listServices());
        this.$emit('notify', { type: 'success', message: '已注册为停用模板，请测试后再启用和授权' });
      } catch (error) {
        this.$emit('error', error);
      }
    },
    async listServices() {
      const services = await api.list() || [];
      this.allServices = services;
      return this.servicesForSelectedCategory(services);
    },
    servicesForSelectedCategory(services = this.allServices) {
      if (!this.selectedCategory) return services;
      return services.filter(service => service.categoryId === this.selectedCategory
        || service.businessGroup === this.selectedCategory);
    },
    async selectCategory(category) {
      this.selectedCategory = category.id || category.code || '';
      this.activeTab = 'services';
      await this.$nextTick();
      this.$refs.catalog?.replaceItems?.(this.servicesForSelectedCategory());
    },
    async loadGatewayAssets() {
      try {
        this.gatewayAssets = await assetsApi.listHttp() || [];
      } catch (error) {
        this.$emit('error', error);
      }
    },
    async testService(item, args) {
      return api.test(item.id, args);
    },
    async testMarketService(row) {
      if (this.busy) return;
      this.busy = true;
      try {
        const service = (await api.list()).find(item => item.id === row.serviceId);
        if (!service) throw new Error('模板已移除，请刷新市场');
        const title = service.title || service.toolName;
        const args = await this.$refs.apiTestParameterDialog.open({
          title: title + ' 请求测试',
          schema: service.inputSchema || service.inputSchemaJson
        });
        const result = await this.testService(service, args);
        this.$emit('notify', buildTestNotification(result));
        this.$emit('result', { title: title + ' 请求测试结果', value: result });
      } catch (error) {
        if (error !== 'cancel' && error !== 'close') this.$emit('error', error);
      } finally {
        this.busy = false;
      }
    }
  }
};

function boolOptions() {
  return [{ value: true, label: '启用' }, { value: false, label: '停用' }];
}
