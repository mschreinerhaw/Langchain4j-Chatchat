import { reportNumbers } from '../utils/reportNumbers.js';
import MarkdownIt from "markdown-it";
import { defineComponent, h, inject, onMounted, ref, watch } from "vue";
import { defineRegistry } from "@json-render/vue";
import VisualizationRenderer from "../../components/VisualizationRenderer.vue";
import { enterpriseUiCatalog } from "./catalog.js";
import AnalyticalReport from "../../components/AnalyticalReport.vue";
import PythonVisualReport from "../../components/PythonVisualReport.vue";
import ReportMarkdown from "../../components/ReportMarkdown.vue";
import { enhanceResultTables } from "../utils/resultTableEnhancer.js";
import { normalizeArtifactHtml } from "../utils/artifactHtmlNormalizer.js";
import { isInternalDocumentRef, stripInternalDocumentRefs } from "../utils/internalDocumentRefs.js";
import { normalizeMarkdownTables } from "../utils/markdownTableNormalizer.js";
import { unwrapMarkdownDocument } from "../utils/markdownDocument.js";
import { linkKnowledgeCitations } from "../utils/knowledgeCitations.js";
import { inlineWebCitationLinks, stripWebCitationMarkersFromHtml } from "../utils/webReferences.js";
import {
  collapseRecordCoverageEvidenceHtml,
  collapseToolExecutionEvidenceHtml
} from "../utils/recordCoverageEvidence.js";

export const ARTIFACT_RESOURCE_LOADER = Symbol("artifact-resource-loader");
export const ARTIFACT_EVENT_DISPATCHER = Symbol("artifact-event-dispatcher");
export const ARTIFACT_VISUALIZATION_PREFERENCES = Symbol("artifact-visualization-preferences");

const markdown = new MarkdownIt({
  html: false,
  linkify: true,
  typographer: true,
  breaks: true
});

markdown.use(reportNumbers);
const defaultLinkOpen = markdown.renderer.rules.link_open
  || ((tokens, index, options, env, self) => self.renderToken(tokens, index, options));
markdown.renderer.rules.link_open = (tokens, index, options, env, self) => {
  tokens[index].attrSet("target", "_blank");
  tokens[index].attrSet("rel", "noopener noreferrer");
  return defaultLinkOpen(tokens, index, options, env, self);
};

function resourceComponent(name, renderResource) {
  return defineComponent({
    name,
    props: {
      resourceId: { type: String, required: true },
      title: { type: String, default: "" },
      tone: { type: String, default: "info" }
    },
    setup(props) {
      const loader = inject(ARTIFACT_RESOURCE_LOADER, null);
      const dispatchArtifactEvent = inject(ARTIFACT_EVENT_DISPATCHER, null);
      const preferences = inject(ARTIFACT_VISUALIZATION_PREFERENCES, null);
      const value = ref(null);
      const loading = ref(true);
      const error = ref("");

      async function load() {
        loading.value = true;
        error.value = "";
        try {
          value.value = loader ? await loader(props.resourceId) : null;
        } catch (loadError) {
          error.value = loadError?.message || "资源加载失败";
        } finally {
          loading.value = false;
        }
      }

      onMounted(load);
      watch(() => props.resourceId, load);
      return () => {
        if (loading.value) {
          return h("div", { class: "artifact-resource-state" }, "正在加载报告内容…");
        }
        if (error.value) {
          return h("div", { class: "artifact-resource-state error", role: "alert" }, error.value);
        }
        return renderResource(value.value, props, dispatchArtifactEvent, preferences?.value || {});
      };
    }
  });
}

export function renderArtifactMarkdownHtml(value = "") {
  const visibleContent = inlineWebCitationLinks(
    linkKnowledgeCitations(stripInternalDocumentRefs(unwrapMarkdownDocument(value))),
    []
  ).content;
  const rendered = enhanceResultTables(stripWebCitationMarkersFromHtml(markdown.render(normalizeMarkdownTables(
    visibleContent
  ))));
  return collapseRecordCoverageEvidenceHtml(collapseToolExecutionEvidenceHtml(rendered));
}

export function renderArtifactHtml(value = "") {
  const visibleContent = inlineWebCitationLinks(String(value || ""), []).content;
  const rendered = stripWebCitationMarkersFromHtml(
    normalizeArtifactHtml(visibleContent, (source) => markdown.render(source))
  );
  return collapseRecordCoverageEvidenceHtml(collapseToolExecutionEvidenceHtml(rendered));
}

const MarkdownResource = resourceComponent("ArtifactMarkdown", (value, props, dispatch, preferences) =>
  h(ReportMarkdown, { class: "artifact-markdown message-markdown", content: String(value || ""),
    preferences, renderMarkdown: renderArtifactMarkdownHtml,
    onPreferenceChange: payload => dispatch?.('preference-change', payload),
    onDrillDown: (payload) => dispatch?.("drill-down", payload) })
);

const AnalyticalReportResource = resourceComponent("ArtifactAnalyticalReport", (value, props, dispatchArtifactEvent, preferences) =>
  h(AnalyticalReport, { report: value, preferences,
    onPreferenceChange: event => dispatchArtifactEvent?.("preference-change", event),
    onDrillDown: (event) => dispatchArtifactEvent?.("drill-down", event, { resourceId: props.resourceId }) })
);

const VisualReportResource=resourceComponent("ArtifactVisualReport",value=>h(PythonVisualReport,{report:value}));
const HtmlResource = resourceComponent("ArtifactHtml", (value) =>
  h("section", {
    class: "artifact-html-document message-markdown",
    innerHTML: renderArtifactHtml(value)
  })
);

const NoticeResource = resourceComponent("ArtifactNotice", (value, props) =>
  h("details", { class: ["artifact-notice", `tone-${props.tone}`] }, [
    h("summary", [
      h("strong", props.title),
      h("span", "展开查看")
    ]),
    h("div", {
      class: "artifact-notice-content",
      innerHTML: stripWebCitationMarkersFromHtml(markdown.render(normalizeMarkdownTables(inlineWebCitationLinks(
        stripInternalDocumentRefs(String(value || "")), []
      ).content)))
    })
  ])
);

const VisualizationResource = resourceComponent("ArtifactVisualization", (value, props, dispatchArtifactEvent, preferences) =>
  value && typeof value === "object"
    ? h(VisualizationRenderer, {
        spec: value,
        preference: preferences?.[`resource:${props.resourceId}`],
        onPreferenceChange: preference => dispatchArtifactEvent?.("preference-change", { slot: `resource:${props.resourceId}`, preference }),
        onDrillDown: (event) => dispatchArtifactEvent?.("drill-down", event, {
          resourceId: props.resourceId
        })
      })
    : h("div", { class: "artifact-resource-state" }, "暂无可视化数据")
);

function evidenceTitle(citation, index) {
  const candidate = String(citation?.title || citation?.name || "").trim();
  const typeLabels = {
    TABLE_FACT: "表格证据",
    DOC_CHUNK: "文档证据",
    WEB_CHUNK: "网页证据"
  };
  const visibleCandidate = stripInternalDocumentRefs(candidate);
  const visibleSource = isInternalDocumentRef(citation?.sourceRef) ? "" : stripInternalDocumentRefs(citation?.sourceRef);
  return typeLabels[candidate.toUpperCase()] || visibleCandidate || visibleSource || `证据 ${index + 1}`;
}

const EvidenceResource = resourceComponent("ArtifactEvidence", (value, props) => {
  const citations = Array.isArray(value) ? value : [];
  return h("details", { class: "artifact-evidence" }, [
    h("summary", [
      h("h4", props.title),
      h("span", `${citations.length} 条`)
    ]),
    h("ol", citations.map((citation, index) => {
      const title = evidenceTitle(citation, index);
      const text = inlineWebCitationLinks(
        stripInternalDocumentRefs(citation?.text || citation?.snippet || citation?.summary || ""), []
      ).content;
      const sourceRef = citation?.sourceRef || citation?.source || "";
      const visibleSourceRef = isInternalDocumentRef(sourceRef) ? "" : stripInternalDocumentRefs(sourceRef);
      const rawUrl = citation?.url || citation?.href || citation?.link || "";
      const url = /^https?:\/\//i.test(String(rawUrl)) ? String(rawUrl) : "";
      const confidence = Number(citation?.confidence);
      const meta = [
        visibleSourceRef && visibleSourceRef !== title ? visibleSourceRef : "",
        Number.isFinite(confidence) && confidence > 0 ? `可信度 ${Math.round(confidence * 100)}%` : ""
      ].filter(Boolean).join(" · ");
      return h("li", { key: `${title}-${index}` }, [
        h("details", { class: "artifact-evidence-item" }, [
          h("summary", [
            h("span", { class: "artifact-evidence-rank" }, String(index + 1)),
            h("span", { class: "artifact-evidence-heading" }, [
              url
                ? h("a", { href: url, target: "_blank", rel: "noopener noreferrer" }, String(title))
                : h("strong", String(title)),
              meta ? h("small", meta) : null
            ])
          ]),
          text ? h("div", {
            class: "artifact-evidence-content message-markdown",
            innerHTML: stripWebCitationMarkersFromHtml(markdown.render(normalizeMarkdownTables(String(text))))
          }) : null
        ])
      ]);
    }))
  ]);
});

export const { registry: enterpriseUiRegistry } = defineRegistry(enterpriseUiCatalog, {
  components: {
    Report: ({ props, children }) => h("article", {
      class: "enterprise-ui-report",
      "data-status": props.status || undefined,
      "data-task-id": props.taskId || undefined
    }, children),
    Html: ({ props }) => h(HtmlResource, props),
    Markdown: ({ props }) => h(MarkdownResource, props),
    VisualReport: ({props})=>h(VisualReportResource,props),
    AnalyticalReport: ({ props }) => h(AnalyticalReportResource, props),
    Notice: ({ props }) => h(NoticeResource, props),
    Visualization: ({ props }) => h(VisualizationResource, props),
    // Evidence resources remain retrievable from the artifact manifest for provenance and
    // auditing, but answer pages intentionally do not render evidence/premise accordions.
    EvidenceList: () => null
  }
});
