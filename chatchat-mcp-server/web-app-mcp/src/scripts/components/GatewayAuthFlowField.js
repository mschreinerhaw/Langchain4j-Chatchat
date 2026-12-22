import GatewayAuthStepEditor from '../../components/GatewayAuthStepEditor.vue';
const newBinding = () => ({ target: 'header', name: '', value: '' });
const newStep = () => ({ path: '', method: 'POST', headers: '{}', query: '{}', body: '', encoding: 'json', outputs: [] });

export const newFlow = () => ({ steps: [newStep()], refreshSteps: [], bindings: [newBinding()] });

export default {
  components: { GatewayAuthStepEditor },
  props: { policy: { type: Object, required: true }, disabled: Boolean },
  data() {
    return {
      groups: [{ key: 'steps', label: '认证流程' }, { key: 'refreshSteps', label: '刷新流程' }],
      activeFlow: 'steps',
      selected: { steps: 0, refreshSteps: 0 }
    };
  },
  computed: { flow() { return this.policy.flow; } },
  methods: {
    newBinding,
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
      this.flow.refreshSteps = enabled ? [newStep()] : [];
      this.selected.refreshSteps = 0;
      this.activeFlow = enabled ? 'refreshSteps' : 'steps';
    },
    ttlChanged(value) { if (!value && this.flow.refreshSteps.length) this.changeRefresh(false); }
  }
};
