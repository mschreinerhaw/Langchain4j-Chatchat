import { API_BASE } from '../../services/config';
import { apiFetch } from '../../services/http';

export default {
  name: 'ImportDatabase',
  props: { assetId: String, modelValue: String },
  emits: ['error', 'update:modelValue'],
  data() {
    return { loading: false, names: [], request: 0 };
  },
  watch: {
    assetId: { immediate: true, handler() { this.load(); } }
  },
  beforeUnmount() { this.request++; },
  methods: {
    async load() {
      const request = ++this.request;
      const saved = request === 1 ? this.modelValue : '';
      this.$emit('update:modelValue', '');
      this.names = [];
      this.loading = !!this.assetId;
      if (!this.assetId) return;
      try {
        const query = new URLSearchParams({ assetId: this.assetId });
        const names = await apiFetch(API_BASE + '/sql/metadata-imports/databases?' + query);
        if (request !== this.request) return;
        this.names = names;
        if (saved && names.includes(saved)) this.$emit('update:modelValue', saved);
        else if (names.length === 1) this.$emit('update:modelValue', names[0]);
      } catch (error) {
        if (request === this.request) this.$emit('error', error);
      } finally {
        if (request === this.request) this.loading = false;
      }
    }
  }
};
