import GatewayAuthFlowField from '../../components/GatewayAuthFlowField.vue';
import { newFlow } from './GatewayAuthFlowField.js';

const endpoint = () => ({ path: '', method: 'POST', headers: '{}', body: '{}', source: 'json', field: 'data.sessionId' });

export default {
  components: { GatewayAuthFlowField },
  props: { modelValue: String, disabled: Boolean, gatewayDraft: Object },
  emits: ['update:modelValue'],
  data() { return { policy: null, savedPolicy: null }; },
  watch: {
    modelValue: {
      immediate: true,
      handler(value) {
        if ((value || '') === (this.policy ? JSON.stringify(this.policy) : '')) return;
        this.savedPolicy = null;
        this.policy = value ? JSON.parse(value) : null;
      }
    },
    policy: {
      deep: true,
      handler(value) {
        const json = value ? JSON.stringify(value) : '';
        if (json !== (this.modelValue || '')) this.$emit('update:modelValue', json);
      }
    }
  },
  methods: {
    toggle(enabled) {
      if (!enabled) this.savedPolicy = this.policy;
      this.policy = enabled ? (this.savedPolicy || { ttlSeconds: 1800, retry: false, flow: newFlow() }) : null;
    },
    upgradeFlow() {
      const convert = step => ({ path: step.path, method: step.method, headers: step.headers, body: step.body,
        encoding: 'json', outputs: [{ name: 'sessionId', source: step.source, field: step.field }] });
      const old = this.policy;
      this.policy = { ttlSeconds: old.ttlSeconds, retry: old.retry, flow: {
        steps: [convert(old.login)], refreshSteps: old.refresh ? [convert(old.refresh)] : [],
        bindings: [{ target: old.target, name: old.name, value: (old.prefix || '') + '{{sessionId}}' }]
      } };
    },
    resetRefresh(seconds) { if (!seconds) this.policy.refresh = null; },
    changeRefresh(enabled) { this.policy.refresh = enabled ? { ...endpoint(), body: '{"sessionId":"{{sessionId}}"}' } : null; },
    clearBody(key) { if (this.policy[key].method === 'GET') this.policy[key].body = ''; }
  }
};
