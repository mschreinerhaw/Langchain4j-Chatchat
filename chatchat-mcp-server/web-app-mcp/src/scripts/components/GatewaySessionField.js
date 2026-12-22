const endpoint = () => ({ path: '', method: 'POST', headers: '{}', body: '{}', source: 'json', field: 'data.sessionId' });

export default {
  props: { modelValue: String, disabled: Boolean },
  emits: ['update:modelValue'],
  data() { return { policy: null }; },
  watch: {
    modelValue: {
      immediate: true,
      handler(value) {
        if (value !== JSON.stringify(this.policy)) this.policy = value ? JSON.parse(value) : null;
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
      this.policy = enabled ? { login: endpoint(), refresh: null, ttlSeconds: 1800, retry: false, target: 'header', name: 'sessionId', prefix: '' } : null;
    },
    resetRefresh(seconds) { if (!seconds) this.policy.refresh = null; },
    changeRefresh(enabled) { this.policy.refresh = enabled ? { ...endpoint(), body: '{"sessionId":"{{sessionId}}"}' } : null; },
    clearBody(key) { if (this.policy[key].method === 'GET') this.policy[key].body = ''; }
  }
};
