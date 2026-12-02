export function answerPdfFileName(message = {}, sourceElement = null) {
  const heading = sourceElement?.querySelector?.("h1, h2, h3")?.textContent || "";
  const fallback = message.agentName || message.modelName || "AI回答";
  const base = String(heading || fallback)
    .replace(/[<>:"/\\|?*\u0000-\u001f]/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 64) || "AI回答";
  const date = new Date(message.timestamp || Date.now()).toISOString().slice(0, 10);
  return `${base}-${date}.pdf`;
}

export function reportExportReference({ reference, conversationId, message }) {
  if (reference) return { reportId: reference };
  if (!conversationId || !message?.id) throw new Error("报告尚未归档");
  return { conversationId, messageId: message.id };
}

function readReportViewState(sourceElement) {
  const source = sourceElement?.querySelector?.("iframe")?.contentWindow;
  if (!source) return Promise.resolve([]);
  const requestId = String(Date.now()) + Math.random().toString(36);
  return new Promise(resolve => {
    function finish(viewState) {
      clearTimeout(timer);
      window.removeEventListener("message", receive);
      resolve(viewState);
    }
    function receive(event) {
      if (event.source === source && event.data?.type === "runtime-html-report-pdf-view-state-ready"
          && event.data.requestId === requestId) {
        const viewState = event.data.viewState;
        finish(Array.isArray(viewState) ? viewState.slice(0, 64)
          .filter(view => Number.isInteger(view?.chartIndex) && view.chartIndex >= 0 && view.chartIndex < 64)
          .map(view => ({
            chartIndex: view.chartIndex,
            start: Number.isFinite(view.start) ? view.start : null,
            end: Number.isFinite(view.end) ? view.end : null,
            hidden: Array.isArray(view.hidden) ? view.hidden.slice(0, 120)
              .filter(index => Number.isInteger(index) && index >= 0 && index < 120) : [],
            transaction: typeof view.transaction === "string" && /^T-[0-9]{3}$/.test(view.transaction)
              ? view.transaction : null,
          })) : []);
      }
    }
    const timer = setTimeout(() => finish([]), 800);
    window.addEventListener("message", receive);
    source.postMessage({ type: "runtime-html-report-pdf-view-state", requestId }, "*");
  });
}

export async function exportRenderedAnswerToPdf({ sourceElement, message = {}, fileName = "", reference = "", conversationId }) {
  const body = reportExportReference({ reference, conversationId, message });
  if (reference) {
    const viewState = await readReportViewState(sourceElement);
    if (viewState.length) body.viewState = viewState;
  }
  const { apiRequest } = await import("../../services/api.js");
  const pdf = await apiRequest("/report-exports/pdf", { method: "POST", body: JSON.stringify(body), responseType: "pdf" });
  const url = URL.createObjectURL(pdf);
  try {
    const link = document.createElement("a");
    link.href = url;
    link.download = fileName || answerPdfFileName(message, sourceElement);
    document.body.append(link);
    link.click();
    link.remove();
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
}
