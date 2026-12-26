import { reportNumbers } from './reportNumbers.js';
import MarkdownIt from "markdown-it";
import katex from "katex";

// Narrative text is Markdown, never an executable HTML document. Preserve reported
// values verbatim; headings, emphasis, lists and tables only change presentation.
const markdown = new MarkdownIt({ html: false, linkify: true, breaks: true, typographer: false });
markdown.use(reportNumbers);
// Report images use the authorized artifact path, never a model-supplied URL.
markdown.renderer.rules.image = (tokens, index, options, env) => {
  const token = tokens[index];
  const alt = markdown.utils.escapeHtml(token.content || "");
  if (!env.inlineImages) return alt;
  const source = token.attrGet("src") || "";
  // Only canonical paths emitted in the sealed delivery projection can match.
  const path = /^(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*\/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*\.png$/i.test(source) ? source : "";
  return `<span data-report-image="${markdown.utils.escapeHtml(path)}">${alt}</span>`;
};
const linkOpen = markdown.renderer.rules.link_open
  || ((tokens, index, options, env, self) => self.renderToken(tokens, index, options));
markdown.renderer.rules.link_open = (tokens, index, options, env, self) => {
  tokens[index].attrSet("target", "_blank");
  tokens[index].attrSet("rel", "noopener noreferrer");
  return linkOpen(tokens, index, options, env, self);
};


function renderMath(source, displayMode) {
  try {
    return katex.renderToString(source, { displayMode, output: "mathml", trust: false, maxExpand: 200, maxSize: 20 });
  } catch {
    return markdown.utils.escapeHtml(source);
  }
}

markdown.inline.ruler.before("escape", "report_math", (state, silent) => {
  const start = state.pos;
  if (!state.env.inlineImages || state.src[start] !== "$" || /\s|\$/.test(state.src[start + 1] || " ")) return false;
  const match = /^\$((?:\\.|[^\n$\\])+)\$(?![\d$])/.exec(state.src.slice(start, state.posMax));
  if (!match || match[1].length > 4096 || /\s$/.test(match[1])) return false;
  if (!silent) state.push("report_math_inline", "", 0).content = match[1];
  state.pos += match[0].length;
  return true;
});
markdown.renderer.rules.report_math_inline = (tokens, index) => renderMath(tokens[index].content, false);

markdown.block.ruler.before("fence", "report_math", (state, start, end, silent) => {
  if (!state.env.inlineImages || state.sCount[start] - state.blkIndent >= 4) return false;
  const first = state.src.slice(state.bMarks[start] + state.tShift[start], state.eMarks[start]).trimEnd();
  if (!first.startsWith("$$")) return false;
  let content = first.slice(2), line = start;
  while (!content.endsWith("$$") && content.length <= 4096 && ++line < end) {
    content += "\n" + state.src.slice(state.bMarks[line] + state.tShift[line], state.eMarks[line]).trimEnd();
  }
  if (!content.endsWith("$$") || content.length > 4096 || !content.slice(0, -2).trim()) return false;
  if (!silent) {
    state.push("report_math_block", "", 0).content = content.slice(0, -2).trim();
    state.line = line + 1;
  }
  return true;
}, { alt: ["paragraph", "reference", "blockquote"] });
markdown.renderer.rules.report_math_block = (tokens, index) => renderMath(tokens[index].content, true) + "\n";

export function renderReportNarrative(value = "", inlineImages = false) {
  const env = { inlineImages };
  const tokens = markdown.parse(String(value ?? ""), env);
  // A whole Markdown document can arrive in a source fence. Code examples inside
  // normal prose keep their literal content and are not reinterpreted as markup.
  if (tokens.length === 1 && tokens[0].type === "fence"
      && ["md", "markdown"].includes(tokens[0].info.trim().toLowerCase())) {
    return markdown.render(tokens[0].content, env);
  }
  return markdown.renderer.render(tokens, markdown.options, env);
}
