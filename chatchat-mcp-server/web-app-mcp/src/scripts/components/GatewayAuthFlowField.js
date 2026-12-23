import GatewayAuthStepEditor from '../../components/GatewayAuthStepEditor.vue';
import { assetsApi } from '../../services/api';
const newBinding = () => ({ target: 'header', name: '', value: '' });
const newStep = () => ({ path: '', method: 'POST', headers: '{}', query: '{}', body: '', encoding: 'json', outputs: [] });

export const newFlow = () => ({ steps: [newStep()], refreshSteps: [], bindings: [newBinding()] });

export default {
  components: { GatewayAuthStepEditor },
  props: { policy: { type: Object, required: true }, disabled: Boolean, gatewayDraft: Object },
  data() {
    return {
      groups: [{ key: 'steps', label: '认证流程' }, { key: 'refreshSteps', label: '刷新流程' }],
      activeFlow: 'steps', savedRefresh: [], stepKeys: new WeakMap(),
      testing: false, testResult: null, revision: 0,
      selected: { steps: 0, refreshSteps: 0 }
    };
  },
  computed: { flow() { return this.policy.flow; } },
  watch: {
    policy: { deep: true, handler: 'clearTest' },
    gatewayDraft: 'clearTest'
  },
  methods: {
    clearTest() {
      this.revision++;
      this.testResult = null;
    },
    async testAuthentication() {
      if (this.testing || this.disabled || !this.gatewayDraft) return;
      if (!this.gatewayDraft.urlTemplate?.trim()) {
        this.testResult = { success: false, message: '请先填写网关基础地址' };
        return;
      }
      const revision = this.revision;
      this.testing = true;
      this.testResult = null;
      try {
        const result = await assetsApi.testAuthentication({
          ...this.gatewayDraft, sessionConfigJson: JSON.stringify(this.policy)
        });
        if (revision === this.revision) this.testResult = result;
      } catch (error) {
        if (revision === this.revision) this.testResult = { success: false, message: error.message || '认证测试失败' };
      } finally {
        this.testing = false;
      }
    },
    newBinding,
    stepKey(step) {
      if (!this.stepKeys.has(step)) this.stepKeys.set(step, Symbol());
      return this.stepKeys.get(step);
    },
    addInvalidation() {
      if (!this.flow.invalidResponses) this.flow.invalidResponses = [];
      this.flow.invalidResponses.push({ field: '', values: [] });
    },
    addStep(key) {
      this.flow[key].push(newStep());
      this.selected[key] = this.flow[key].length - 1;
    },
    removeStep(key) {
      this.flow[key].splice(this.selected[key], 1);
      this.selected[key] = Math.min(this.selected[key], this.flow[key].length - 1);
    },
    move(key, index, delta) {
      const steps = this.flow[key];
      const [step] = steps.splice(index, 1);
      steps.splice(index + delta, 0, step);
      this.selected[key] = index + delta;
    },
    changeRefresh(enabled) {
      if (!enabled) this.savedRefresh = this.flow.refreshSteps;
      this.flow.refreshSteps = enabled ? (this.savedRefresh.length ? this.savedRefresh : [newStep()]) : [];
      this.selected.refreshSteps = 0;
      this.activeFlow = enabled ? 'refreshSteps' : 'steps';
    },
    ttlChanged(value) { if (!value && this.flow.refreshSteps.length) this.changeRefresh(false); }
  }
};
