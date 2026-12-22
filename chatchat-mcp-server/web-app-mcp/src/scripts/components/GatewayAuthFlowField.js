const newOutput = () => ({ name: '', source: 'json', field: '' });
const newBinding = () => ({ target: 'header', name: '', value: '' });
const newStep = () => ({ path: '', method: 'POST', headers: '{}', query: '{}', body: '{}', encoding: 'json', outputs: [newOutput()] });

export const newFlow = () => ({ steps: [newStep()], refreshSteps: [], bindings: [newBinding()] });

export default {
  props: { policy: { type: Object, required: true }, disabled: Boolean },
  data() {
    return {
      groups: [{ key: 'steps', label: '认证流程' }, { key: 'refreshSteps', label: '刷新流程' }],
      methods: ['GET', 'POST', 'PUT', 'PATCH', 'DELETE']
    };
  },
  computed: { flow() { return this.policy.flow; } },
  methods: {
    newOutput,
    newBinding,
    addStep(key) { this.flow[key].push(newStep()); },
    move(key, index, delta) {
      const steps = this.flow[key];
      const [step] = steps.splice(index, 1);
      steps.splice(index + delta, 0, step);
    },
    changeRefresh(enabled) { this.flow.refreshSteps = enabled ? [newStep()] : []; },
    ttlChanged(value) { if (!value) this.flow.refreshSteps = []; },
    methodChanged(step) { if (step.method === 'GET') step.body = ''; }
  }
};
