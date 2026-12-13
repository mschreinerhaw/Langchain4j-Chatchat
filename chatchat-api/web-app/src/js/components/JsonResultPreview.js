import JsonResultNode from '../../components/JsonResultNode.vue';

function reportRow(value) {
  const rows = Array.isArray(value) ? value : value?.rows;
  const row = Array.isArray(rows) && rows.length === 1 ? rows[0] : value;
  return typeof row?.reportMarkdown === 'string' ? row : null;
}

export function parseAnalysisResult(source) {
  let hasNumberSource = true;
  let hasUnsafeNumber = false;
  try {
    const clean = source.replace(/^\uFEFF/, '');
    const original = JSON.parse(clean);
    const row = reportRow(original);
    const markdown = row?.reportMarkdown.trim() || '';
    const bodyOnly = row && Object.keys(row).length === 1
      && (row === original || Array.isArray(original) || Object.keys(original).length === 1);
    const node = bodyOnly ? null : JSON.parse(clean, (key, value, context) => {
      if (key === 'reportMarkdown' && row && value === row.reportMarkdown) return undefined;
      if (value !== null && typeof value === 'object') {
        const entries = Object.entries(value);
        return entries.length ? { entries } : { text: '暂无数据' };
      }
      if (typeof value === 'number') {
        if (context?.source === undefined) {
          hasNumberSource = false;
          if (!Number.isSafeInteger(value)) hasUnsafeNumber = true;
        }
        return { text: context?.source ?? (Object.is(value, -0) ? '-0' : String(value)) };
      }
      return { text: value == null || value === '' ? '—' : String(value) };
    });
    // Older WebViews can round a decimal to an integer before the reviver sees it.
    if (!hasNumberSource && (hasUnsafeNumber || /\d[.eE]/.test(clean.replace(/"(?:[^"\\]|\\.)*"/g, '')))) {
      return { markdown, unavailable: true };
    }
    return { node, markdown, unavailable: !node && !markdown };
  } catch {
    return { unavailable: true };
  }
}

export default {
  name: 'JsonResultPreview',
  components: { JsonResultNode },
  props: {
    result: { type: Object, required: true }
  }
};
