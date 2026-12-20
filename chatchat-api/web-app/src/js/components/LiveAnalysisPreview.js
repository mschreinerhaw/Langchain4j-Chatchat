export default {
  props: {
    label: {type: String, default: "Agent 过程输出"},
    content: {type: String, required: true},
    renderMarkdown: {type: Function, required: true}
  }
};
