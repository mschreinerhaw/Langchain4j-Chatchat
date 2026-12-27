// Match display text only. Never parse or reformat the underlying decimal.
export const signed = /(?<![\w.+＋−－/\-])([+＋−－-])(?:(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?|\.\d+)(?:[eE][+-]?\d+)?[%％‰]?(?!\d|[.\-/:]\d)/gu;

export function reportParts(value, decorate) {
  const text = String(value);
  const parts = [];
  let start = 0;
  for (const match of text.matchAll(signed)) {
    if (match.index > start) parts.push(text.slice(start, match.index));
    parts.push(decorate(match[0], '+＋'.includes(match[1]) ? 'report-plus' : 'report-minus'));
    start = match.index + match[0].length;
  }
  if (start < text.length) parts.push(text.slice(start));
  return parts;
}

// Only decorate regular text tokens. Code, math, link labels and attributes stay literal.
export function reportNumbers(md) {
  md.core.ruler.push('report_numbers', state => {
    for (const block of state.tokens) {
      if (block.type !== 'inline') continue;
      let linked = false;
      for (const token of block.children) {
        if (token.type === 'link_open') linked = true;
        if (token.type === 'link_close') linked = false;
        if (!linked && token.type === 'text' && /[+＋−－-]\.?\d/.test(token.content)) {
          token.type = 'report_number_text';
        }
      }
    }
  });
  md.renderer.rules.report_number_text = (tokens, i) =>
    reportParts(md.utils.escapeHtml(tokens[i].content),
      (number, css) => `<span class="${css}">${number}</span>`).join('');
}
