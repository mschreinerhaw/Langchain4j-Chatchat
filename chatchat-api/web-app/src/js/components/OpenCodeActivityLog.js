export default {
  props: {rows: {type: Array, default: () => []}},
  data: () => ({following: true}),
  watch: {
    rows: {flush: 'post', handler() { this.scrollToLatest(); }}
  },
  mounted() { this.scrollToLatest(); },
  methods: {
    recordScroll() {
      const log = this.$refs.log;
      this.following = log.scrollHeight - log.scrollTop - log.clientHeight < 32;
    },
    scrollToLatest() {
      const log = this.$refs.log;
      if (log && this.following) log.scrollTop = log.scrollHeight;
    }
  }
};
