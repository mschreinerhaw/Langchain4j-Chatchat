export default {
  props: { modelValue: String, disabled: Boolean },
  emits: ['update:modelValue'],
  data() { return { rows: [], rawMode: false, error: '', lastEmitted: undefined }; },
  watch: {
    modelValue: {
      immediate: true,
      handler(value) {
        if (value === this.lastEmitted) return;
        this.error = '';
        try {
          const object = JSON.parse(value || '{}');
          if (!object || typeof object !== 'object' || Array.isArray(object)) throw Error('object required');
          this.rows = Object.entries(object).map(([key, value]) => ({ key, value }));
          this.rawMode = false;
        } catch {
          this.rawMode = true;
        }
      }
    }
  },
  methods: {
    displayValue(value) { return typeof value === 'string' ? value : JSON.stringify(value); },
    changeValue(row, value) {
      row.value = value;
      this.publish();
    },
    add() { this.rows.push({ key: '', value: '' }); },
    remove(index) { this.rows.splice(index, 1); this.publish(); },
    publish() {
      const entries = new Map();
      this.error = '';
      for (const row of this.rows) {
        if (!row.key && row.value === '') continue;
        if (!row.key || entries.has(row.key)) {
          this.error = '请填写唯一的参数名';
          break;
        }
        entries.set(row.key, row.value);
      }
      const value = this.error ? 'Invalid parameter keys' : JSON.stringify(Object.fromEntries(entries));
      this.lastEmitted = value;
      this.$emit('update:modelValue', value);
    }
  }
};
