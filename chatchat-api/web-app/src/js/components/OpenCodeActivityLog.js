import { agentDisplayLabel } from '../utils/runtimeObservationPresentation';

export default {
  data() { return {expanded: false}; },
  props: {completed: Boolean, rows: {type: Array, default: () => []}},
  computed: {latestRows() { return this.expanded ? this.rows : this.rows.slice(-8); }},
  watch: {
    latestRows: {flush: 'post', handler() { this.scrollToLatest(); }}
  },
  mounted() { this.scrollToLatest(); },
  methods: {
    agentDisplayLabel,
    scrollToLatest() {
      const log = this.$refs.log;
      if (log && !this.expanded) log.scrollTop = log.scrollHeight;
    }
  }
};
