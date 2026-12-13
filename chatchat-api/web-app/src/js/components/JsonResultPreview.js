import { computed } from 'vue';
import JsonResultNode from '../../components/JsonResultNode.vue';

export default {
  name: 'JsonResultPreview',
  components: { JsonResultNode },
  props: {
    name: { type: String, required: true },
    source: { type: String, required: true }
  },
  setup(props) {
    const document = computed(() => {
      let hasNumberSource = true;
      let hasUnsafeNumber = false;
      try {
        const node = JSON.parse(props.source.replace(/^\uFEFF/, ''), (_key, value, context) => {
          if (value !== null && typeof value === 'object') {
            const entries = Object.entries(value);
            if (entries.length) return { entries, array: Array.isArray(value) };
            return { text: Array.isArray(value) ? '[]' : '{}' };
          }
          if (typeof value === 'number') {
            // Older WebViews do not provide the original decimal representation.
            if (context?.source === undefined) {
              hasNumberSource = false;
              if (!Number.isSafeInteger(value)) hasUnsafeNumber = true;
            }
            return { text: context?.source ?? (Object.is(value, -0) ? '-0' : String(value)) };
          }
          return { text: typeof value === 'string' ? JSON.stringify(value) : String(value) };
        });
        // A decimal can already have rounded to an integer by the time the reviver sees it.
        if (!hasNumberSource && (hasUnsafeNumber || /\d[.eE]/.test(props.source.replace(/"(?:[^"\\]|\\.)*"/g, '')))) {
          return { message: '为保留数值精度，显示 JSON 原文。' };
        }
        return { node };
      } catch {
        return { message: '文件无法解析为 JSON，以下为原文。' };
      }
    });
    return { document };
  }
};
