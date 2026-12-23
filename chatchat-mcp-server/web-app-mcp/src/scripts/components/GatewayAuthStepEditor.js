import GatewayKeyValueField from '../../components/GatewayKeyValueField.vue';

export default {
  components: { GatewayKeyValueField },
  props: { step: { type: Object, required: true }, disabled: Boolean },
  data() { return { tab: 'query', bodyMode: 'none', savedBody: '', resumeMode: 'none', methods: ['GET','POST','PUT','PATCH','DELETE'] }; },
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
        this.resumeMode = this.bodyMode;
        this.changeBodyMode('none');
        if (this.tab === 'body') this.tab = 'query';
      } else if (this.resumeMode !== 'none') {
        this.changeBodyMode(this.resumeMode);
        this.resumeMode = 'none';
      }
    },
    changeBodyMode(mode) {
      this.bodyMode = mode;
      if (mode === 'none') {
        if (this.step.body) this.savedBody = this.step.body;
        this.step.body = '';
      } else {
        this.step.encoding = mode;
        if (!this.step.body) this.step.body = this.savedBody || '{}';
      }
    }
  }
};
