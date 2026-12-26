import { computed, defineComponent, onMounted, reactive, ref } from 'vue';
import { apiRequest } from '../../services/api';
import SiloBucketView from '../../views/SiloBucketView.vue';
import '../../styles/pages/permission-workspace.css';

export default defineComponent({
  name: 'SharedSpaceView',
  components: { SiloBucketView },
  props: { admin: { type: Boolean, default: true } },
  emits: ['back'],
  setup(props) {
    const root = '/shared-spaces';
    const mib = 1024 * 1024;
    const mode = computed(() => props.admin ? '?admin=true' : '?admin=false');
    const credentials = reactive({ accessKey: '', secretKey: '' });
    const authorized = ref(!props.admin);
    const loading = ref(true);
    const busy = ref(false);
    const error = ref('');
    const notice = ref('');
    const spaces = ref([]);
    const selected = ref(null);
    const editing = ref(null);
    const users = ref([]);
    const members = ref([]);
    const files = ref([]);
    const page = ref(1);
    const area = ref(props.admin ? 'spaces' : 'files');
    const tab = ref('files');
    const fileSource = ref('bucket');
    const fileInput = ref(null);
    const quotaUser = ref('');
    const personal = ref(null);
    const platformAdmin = ref(false);
    const minBytes = ref(mib);
    const unit = ref('GiB');
    const factor = computed(() => unit.value === 'GiB' ? mib * 1024 : mib);
    const proposed = computed(() => Math.round(personal.value?.limit * factor.value));
    const quotaError = computed(() => {
      if (!personal.value) return '';
      if (!Number.isSafeInteger(proposed.value) || proposed.value > 1024 ** 4) return '配额上限为 1 TiB';
      if (proposed.value < personal.value.usedBytes) return '配额不能低于当前已用空间';
      if (proposed.value < minBytes.value) return '配额不能低于单文件上限 ' + size(minBytes.value);
      return '';
    });
    function changeUnit(event) {
      const bytes = proposed.value;
      unit.value = event.target.value;
      personal.value.limit = bytes / factor.value;
    }
    function applyQuota(quota) {
      unit.value = quota.quotaBytes % mib === 0 && quota.quotaBytes % (1024 * mib) !== 0 ? 'MiB' : 'GiB';
      personal.value = { ...quota, limit: quota.quotaBytes / factor.value };
    }
    const memberUser = ref('');
    const memberAccess = ref('READER');
    const canEdit = computed(() => props.admin || selected.value?.access === 'EDITOR');

    const request = (path = '', options = {}) => apiRequest(root + path, { cache: 'no-store', ...options });
    const json = (method, data) => ({ method, body: JSON.stringify(data) });
    const itemPath = () => '/' + encodeURIComponent(selected.value.id);
    const size = bytes => bytes >= 1024 * mib ? Number((bytes / (1024 * mib)).toFixed(2)) + ' GiB' : bytes < mib ? (bytes / 1024).toFixed(1) + ' KiB' : (bytes / mib).toFixed(1) + ' MiB';
    const showError = failure => { error.value = failure.message; };

    async function run(operation, message = '') {
      if (busy.value) return;
      busy.value = true;
      error.value = '';
      notice.value = '';
      try {
        await operation();
        notice.value = message;
      } catch (failure) {
        showError(failure);
        if (props.admin && failure.status === 403 && authorized.value) {
          try { if (!await request('/session')) resetAdmin(); }
          catch { resetAdmin(); }
        }
      } finally { busy.value = false; }
    }

    function resetAdmin() {
      platformAdmin.value = false;
      quotaUser.value = '';
      authorized.value = false;
      selected.value = null;
      editing.value = null;
      personal.value = null;
      spaces.value = [];
      users.value = [];
      files.value = [];
      members.value = [];
      area.value = 'spaces';
    }

    async function refreshSpaces() {
      spaces.value = await request(mode.value);
      if (selected.value) selected.value = spaces.value.find(space => space.id === selected.value.id) || null;
    }

    async function loadAdmin() {
      await Promise.all([refreshSpaces(), request('/users').then(value => { users.value = value; })]);
    }

    async function login() {
      await run(async () => {
        if (location.protocol !== 'https:' && !['localhost', '127.0.0.1', '[::1]'].includes(location.hostname))
          throw new Error('请通过 HTTPS 进入空间管理后登录');
        try { await request('/session', json('POST', credentials)); }
        finally { credentials.secretKey = ''; }
        authorized.value = true;
        await loadAdmin();
      });
    }

    function logout() {
      return run(async () => {
        await request('/session', { method: 'DELETE' });
        resetAdmin();
      });
    }

    function startCreate() {
      selected.value = null;
      editing.value = { name: '', limit: 2048, archived: false };
    }

    function startEdit() {
      const current = selected.value;
      editing.value = { name: current.name, limit: Math.ceil(current.quotaBytes / mib), archived: current.archived };
    }

    function saveSpace() {
      return run(async () => {
        const values = editing.value;
        const payload = { name: values.name, quotaBytes: values.limit * mib, archived: values.archived };
        const id = selected.value ? selected.value.id : await request('', json('POST', payload));
        if (selected.value) await request(itemPath(), json('PUT', payload));
        await refreshSpaces();
        await pickSpace(spaces.value.find(space => space.id === id));
      }, '空间已保存');
    }

    async function pickSpace(space) {
      selected.value = space || null;
      editing.value = null;
      files.value = [];
      members.value = [];
      tab.value = 'files';
      page.value = 1;
      memberUser.value = '';
      await refreshDetails();
    }
    const selectSpace = space => run(() => pickSpace(space));

    async function refreshDetails() {
      if (!selected.value || area.value === 'quotas') return;
      if (area.value === 'spaces') {
        members.value = await request(itemPath() + '/members');
      } else {
        files.value = await requestFiles(tab.value, page.value);
      }
    }

    const requestFiles = (view, pageNumber) =>
      request(itemPath() + '/files' + mode.value + '&trash=' + (view === 'trash') + '&page=' + pageNumber);

    function switchArea(nextArea, source = 'bucket') {
      if (nextArea === area.value && (nextArea !== 'files' || fileSource.value === source)) return;
      return run(async () => {
        area.value = nextArea;
        editing.value = null;
        if (nextArea === 'files') {
          fileSource.value = source;
          if (source === 'bucket') return;
          await pickSpace(selected.value || spaces.value.find(space => !space.archived) || spaces.value[0]);
        } else {
          await refreshDetails();
        }
      });
    }

    function refreshFiles() {
      return run(async () => {
        await refreshSpaces();
        if (!selected.value) {
          await pickSpace(spaces.value.find(space => !space.archived) || spaces.value[0]);
        } else {
          if (!canEdit.value) tab.value = 'files';
          await refreshDetails();
        }
      });
    }

    function switchTab(name) {
      return run(async () => {
        files.value = await requestFiles(name, 1);
        tab.value = name;
        page.value = 1;
      });
    }
    function changePage(offset) {
      return run(async () => {
        const nextPage = page.value + offset;
        files.value = await requestFiles(tab.value, nextPage);
        page.value = nextPage;
      });
    }
    function assign() {
      return run(async () => {
        await request(itemPath() + '/members/' + encodeURIComponent(memberUser.value), json('PUT', { access: memberAccess.value }));
        memberUser.value = '';
        await refreshDetails();
      }, '成员权限已保存');
    }
    function revoke(member) {
      return run(async () => {
        await request(itemPath() + '/members/' + encodeURIComponent(member.userId), { method: 'DELETE' });
        await refreshDetails();
      }, '成员授权已撤销');
    }
    async function fetchQuota() {
      const quota = await request('/users/' + encodeURIComponent(quotaUser.value) + '/quota');
      applyQuota(quota);
    }
    function readPersonal() {
      personal.value = null;
      if (!quotaUser.value) return;
      return run(fetchQuota);
    }
    function savePersonal() {
      if (!personal.value || quotaError.value || proposed.value === personal.value.quotaBytes) return;
      return run(async () => {
        const quota = await request('/users/' + encodeURIComponent(quotaUser.value) + '/quota',
          json('PUT', { quotaBytes: proposed.value }));
        applyQuota(quota);
      }, '用户配额已保存');
    }
    function upload(event) {
      const file = event.target.files[0];
      event.target.value = '';
      if (!file) return;
      return run(async () => {
        const body = new FormData();
        body.append('file', file);
        await request(itemPath() + '/files' + mode.value, { method: 'POST', body });
        await refreshSpaces();
        const updatedFiles = await requestFiles(tab.value, 1);
        page.value = 1;
        files.value = updatedFiles;
      }, '文件已上传');
    }
    function download(file) {
      return run(async () => {
        const blob = await request(itemPath() + '/files/' + encodeURIComponent(file.id) + mode.value, { responseType: 'blob' });
        const anchor = document.createElement('a');
        anchor.href = URL.createObjectURL(blob);
        anchor.download = file.name;
        anchor.click();
        setTimeout(() => URL.revokeObjectURL(anchor.href), 1000);
      });
    }
    function changeFile(file) {
      return run(async () => {
        const restoring = tab.value === 'trash';
        await request(itemPath() + '/files/' + encodeURIComponent(file.id) + (restoring ? '/restore' : '') + mode.value,
          { method: restoring ? 'POST' : 'DELETE' });
        files.value = files.value.filter(item => item.id !== file.id);
        const nextPage = files.value.length ? page.value : Math.max(1, page.value - 1);
        files.value = await requestFiles(tab.value, nextPage);
        page.value = nextPage;
      }, tab.value === 'trash' ? '文件已恢复' : '文件已移入回收站');
    }

    onMounted(async () => {
      try {
        if (props.admin) {
          const access = await request('/access');
          authorized.value = access.authorized;
          platformAdmin.value = access.platformAdmin;
          minBytes.value = access.minQuotaBytes;
          if (authorized.value) {
            await loadAdmin();
            if (platformAdmin.value) {
              area.value = 'quotas';
              if (users.value.some(user => user.id === access.userId)) {
                quotaUser.value = access.userId;
                await fetchQuota();
              }
            }
          }
        } else await refreshSpaces();
      } catch (failure) { showError(failure); }
      finally { loading.value = false; }
    });

    return {
      platformAdmin, unit, proposed, quotaError, changeUnit, authorized, loading, busy, error, notice, credentials, area, users, quotaUser, personal,
      spaces, selected, editing, tab, fileSource, canEdit, memberUser, memberAccess, members, fileInput, files, page,
      size, login, logout, readPersonal, savePersonal, startCreate, startEdit, selectSpace, saveSpace,
      switchArea, switchTab, refreshFiles, assign, revoke, upload, download, changeFile, changePage,
    };
  },
});
