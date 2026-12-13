import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue';
import { File, FileImage, FileJson, FileSpreadsheet, FileText, LoaderCircle, X } from '@lucide/vue';
import ExplorationDataTable from '../../components/ExplorationDataTable.vue';
import { apiRequest } from '../../services/api.js';
import { previewChatFile } from '../utils/chatAttachmentPreview.js';

const iconTypes = {
  png: FileImage, jpg: FileImage, jpeg: FileImage, webp: FileImage, gif: FileImage,
  xlsx: FileSpreadsheet, csv: FileSpreadsheet, json: FileJson, jsonl: FileJson,
  pdf: FileText, docx: FileText, txt: FileText, md: FileText
};

export default {
  components: { ExplorationDataTable, LoaderCircle, X },
  props: {
    files: { type: Array, required: true },
    workspaceContext: { type: Object, default: null },
    editable: Boolean,
    disabled: Boolean
  },
  emits: ['remove-file', 'retry-file'],
  setup(props) {
    const dialog = ref(null);
    const selected = ref(null);
    const preview = ref(null);
    const loading = ref(false);
    const error = ref('');
    let activeRequest;
    const cards = computed(() => props.files.map(file => {
      const name = file.name || file.fileName || '';
      const extension = name.includes('.') ? name.split('.').at(-1).toLowerCase() : '';
      return { file, name, extension, icon: iconTypes[extension] || File, id: file.asset?.id || file.id,
        key: file.clientId || file.id, size: file.file?.size ?? file.size,
        canPreview: Object.hasOwn(iconTypes, extension) && Boolean(file.file || file.asset?.id || file.id) };
    }));
    function close() {
      activeRequest?.abort();
      activeRequest = null;
      if (preview.value?.url) URL.revokeObjectURL(preview.value.url);
      preview.value = null;
      if (dialog.value?.open) {
        if (dialog.value.close) dialog.value.close();
        else dialog.value.removeAttribute('open');
      }
      selected.value = null;
    }
    async function open(card) {
      close();
      const request = new AbortController();
      activeRequest = request;
      selected.value = card;
      loading.value = true;
      error.value = '';
      await nextTick();
      if (request.signal.aborted) return;
      if (dialog.value?.showModal) dialog.value.showModal();
      else dialog.value?.setAttribute('open', '');
      try {
        const blob = card.file.file || await apiRequest(
          '/interactions/user-assets/' + encodeURIComponent(card.id) + '/content',
          { responseType: 'blob', signal: request.signal, cache: 'no-store',
            workspaceContext: props.workspaceContext }
        );
        if (request.signal.aborted) return;
        const result = await previewChatFile(blob, card.extension);
        if (!request.signal.aborted) {
          preview.value = result.image ? { url: URL.createObjectURL(result.image) } : result;
        }
      } catch {
        if (!request.signal.aborted) error.value = '暂时无法预览此文件。';
      } finally {
        if (!request.signal.aborted) loading.value = false;
      }
    }
    watch(cards, value => {
      if (selected.value && !value.some(card => card.key === selected.value.key)) close();
    });
    onBeforeUnmount(close);
    function sizeLabel(bytes) {
      if (!Number.isFinite(bytes) || bytes < 0) return '';
      if (bytes < 1024) return bytes + ' B';
      if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
      return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
    }
    return { cards, dialog, selected, preview, loading, error, open, close, sizeLabel };
  }
};
