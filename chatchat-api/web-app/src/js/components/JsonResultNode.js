import { ref } from 'vue';

export default {
  name: 'JsonResultNode',
  props: {
    node: { type: Object, required: true },
    expanded: Boolean
  },
  setup(props) {
    const open = ref(props.expanded);
    const limit = ref(50);
    return { open, limit };
  }
};
