import { defineComponent, h, ref } from "vue";
import PythonReportChart from "../../components/PythonReportChart.vue";
import { renderReportNarrative } from "../utils/reportNarrative";
import { downloadMarkdownReport } from "../utils/pythonVisualReport";

export default defineComponent({
  name: "NativeMarkdownReport",
  props: { report: { type: Object, required: true } },
  setup(props) {
    const downloading = ref(false);
    const error = ref("");

    async function download() {
      downloading.value = true;
      error.value = "";
      try {
        await downloadMarkdownReport(props.report.markdownReport.entryFileId);
      } catch {
        error.value = "图文报告打包失败，请稍后重试。";
      } finally {
        downloading.value = false;
      }
    }

    function MarkdownBody() {
      const template = document.createElement("template");
      template.innerHTML = renderReportNarrative(props.report.markdown?.replace(/^<!-- runtime-report-status: partial -->\r?\n/, ""), true);
      const images = props.report.markdownReport.images || {};
      function render(node) {
        if (node.nodeType === Node.TEXT_NODE) return node.textContent;
        if (node.nodeType !== Node.ELEMENT_NODE) return null;
        if (node.hasAttribute("data-report-image")) {
          const path = node.getAttribute("data-report-image");
          const chart = Object.hasOwn(images, path) ? images[path] : null;
          return chart
            ? h(PythonReportChart, { chart: { ...chart, title: node.textContent || chart.title }, inlineImage: true })
            : h("span", { role: "status" }, `图片不可用 · ${node.textContent || path}`);
        }
        const attributes = Object.fromEntries(Array.from(node.attributes, attr => [attr.name, attr.value]));
        return h(node.localName, attributes, Array.from(node.childNodes, render));
      }
      return h("div", { class: "report-body" }, Array.from(template.content.childNodes, render));
    }
    return { MarkdownBody, download, downloading, error };
  },
});
