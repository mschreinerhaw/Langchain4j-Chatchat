import GatewayKeyValueField from '../../components/GatewayKeyValueField.vue';

export default {
  components: { GatewayKeyValueField },
  props: { step: { type: Object, required: true }, disabled: Boolean },
  data() { return { tab: 'query', bodyMode: 'none', methods: ['GET','POST','PUT','PATCH','DELETE'] }; },
  watch: {
    step: {
      immediate: true,
      handler(step) {
        this.bodyMode = !step.body ? 'none' : step.encoding === 'form' ? 'form' : 'json';
        if (step.method === 'GET' && this.tab === 'body') this.tab = 'query';
      }
    }
  },
  methods: {
    changeMethod(method) {
      if (method === 'GET') {
        this.step.body = '';
        this.bodyMode = 'none';
        if (this.tab === 'body') this.tab = 'query';
      }
    },
    changeBodyMode(mode) {
      this.bodyMode = mode;
      if (mode === 'none') this.step.body = '';
      else {
        this.step.encoding = mode;
        if (!this.step.body) this.step.body = '{}';
      }
    }
  }
};
