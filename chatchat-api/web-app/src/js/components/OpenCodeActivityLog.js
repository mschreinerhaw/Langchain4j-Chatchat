import { agentDisplayLabel } from '../utils/runtimeObservationPresentation';

export default {
  props: {rows: {type: Array, default: () => []}},
  computed: {latestRows() { return this.rows.slice(-8); }},
  watch: {
    latestRows: {flush: 'post', handler() { this.scrollToLatest(); }}
  },
  mounted() { this.scrollToLatest(); },
  methods: {
    agentDisplayLabel,
    scrollToLatest() {
      const log = this.$refs.log;
      if (log) log.scrollTop = log.scrollHeight;
    }
  }
};
