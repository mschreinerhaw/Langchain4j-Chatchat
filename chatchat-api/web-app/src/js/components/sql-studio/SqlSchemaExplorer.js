import {
  defineComponent,
  ref,
  computed,
  watch,
  onBeforeUnmount,
  onActivated,
  onDeactivated,
} from "vue";
import * as api from "../../../services/sqlStudioApi";
import SqlSearchSelect from "../../../components/sql-studio/SqlSearchSelect.vue";
import { Database, RefreshCw, CircleCheck, LoaderCircle } from '@lucide/vue';
import { readWorkspaceDraft, saveWorkspaceDraft } from "../../utils/workspaceDrafts";
import { SqlMetadataSession, StaleMetadataRequest } from "../../utils/sqlMetadataSession";
import {
  namespaceKey,
  qualifiedSqlTable,
  quoteSqlIdentifier,
  schemaSuggestions,
} from "../../editor/sqlSchemaCompletion";

export default defineComponent({
  name: "SqlSchemaExplorer",
  components: { SqlSearchSelect, Database, RefreshCw, CircleCheck, LoaderCircle },
  props: { projectId: String, fileId: String, filePath: String, controlsTarget: Object, identity: Object, locked: Boolean, dialect: { type: String, default: "spark" } },
  emits: ["explore", "insert", "dialect", "selection-count"],
  setup(componentProps, { expose: exposeComponent, emit: emitEvent }) {
    const props = componentProps;
    const emit = emitEvent;
    const providers = ref([]),
      serviceId = ref(""),
      assets = ref([]),
      assetRef = ref(""),
      namespaces = ref([]), namespacesLoaded = ref(false),
      selectedNamespace = ref("");
    const context = ref(null),
      sourceDialect = ref(""),
      tables = ref([]),
      fields = ref({}),
      expanded = ref({});
    const busy = ref(false),
      error = ref(""),
      query = ref(""),
      total = ref(0),
      tablesMore = ref(false),
      tablePage = ref(1),
      assetsMore = ref(false),
      namespacesMore = ref(false);
    const selectedTables = ref([]), navigationOpen=ref(false);
    const namespaceLabel = computed(() => {
      const dialect = sourceDialect.value.toLowerCase();
      if (['oracle', 'postgres', 'postgresql'].includes(dialect)) return '数据库 / Schema';
      if (['mysql', 'hive', 'spark', 'clickhouse', 'doris'].includes(dialect)) return '数据库';
      return '数据库 / Schema';
    });
    const assetOptions = computed(() => [{ value:'', label:'选择授权数据源' }, ...assets.value.map(item=>({
      value:item.assetRef, label:item.displayName || item.name || item.assetRef }))]);
    const namespaceOptions = computed(() => [{value:'',label:'全部授权库'}, ...namespaces.value.map(item=>({
      value:namespaceKey(item),label:[item.database,item.schema].filter((v,i,a)=>v && a.indexOf(v)===i).join(' / ') }))]);
    const savedSelectionKey = () => `sql-studio-source-${props.projectId}-${props.fileId}`;
    function rememberSelection() {
      if (props.fileId && context.value) saveWorkspaceDraft(savedSelectionKey(), props.identity, {
        serviceId: serviceId.value, assetRef: assetRef.value, namespace: selectedNamespace.value,
      });
    }
    function forgetSelection() {
      if (props.fileId) saveWorkspaceDraft(savedSelectionKey(), props.identity, null);
    }
    watch(selectedTables, (value) => emit("selection-count", value.length));
    const tablePageSize = ref(50),
      tableList = ref(null),
      submittedQuery = ref("");
    const tablePages = computed(() => Math.max(1, Math.ceil(total.value / tablePageSize.value)));
    let tablesLoaded = false, serial = 0,
      assetPage = 1,
      assetSnapshot,
      namespacePage = 1,
      active = true;
    function clearRows() {
      tablesLoaded = false;
      tables.value = [];
      fields.value = {};
      expanded.value = {};
      total.value = 0;
      tablesMore.value = false;
      tablePage.value = 1;
    }
    const session = new SqlMetadataSession(
      (scope, args) =>
        api.sqlMetadataOperation(scope.projectId, scope.discoveryId, scope.bindingId, args),
      () => {
        clearRows();
        namespaces.value = [];
        namespacesLoaded.value = false;
        namespacesMore.value = false;
      }
    );
    const namespaceSession = new SqlMetadataSession(
      (scope, args) =>
        api.sqlMetadataOperation(scope.projectId, scope.discoveryId, scope.bindingId, args),
      () => {
        namespaces.value = [];
        namespacesLoaded.value = false;
        namespacesMore.value = false;
        clearRows();
      }
    );
    function scopeOf(value) {
      return {
        identity: JSON.stringify(props.identity || {}),
        projectId: props.projectId,
        discoveryId: value.discoveryId,
        ...value.bindings[0],
      };
    }
    function bind(value) {
      context.value = value;
      const binding = value?.bindings?.[0];
      sourceDialect.value = binding?.sourceDialect || "";
      session.bind(
        binding
          ? {
              identity: JSON.stringify(props.identity || {}),
              projectId: props.projectId,
              discoveryId: value.discoveryId,
              ...binding,
            }
          : null
      );
      clearRows();
    }
    async function run(action) {
      const turn = serial;
      error.value = "";
      busy.value = true;
      try {
        await action(turn);
      } catch (ex) {
        if (turn === serial && !(ex instanceof StaleMetadataRequest)) {
          error.value = ex.message || "元数据读取失败";
          session.invalidate();
        }
      } finally {
        if (turn === serial) busy.value = false;
      }
    }
    async function initialize() {
      busy.value = false;
      selectedTables.value = [];
      serial++;
      session.bind(null);
      namespaceSession.bind(null);
      context.value = null;
      providers.value = [];
      serviceId.value = "";
      assets.value = [];
      assetRef.value = "";
      namespaces.value = [];
        namespacesLoaded.value = false;
      selectedNamespace.value = "";
      query.value = "";
      submittedQuery.value = "";
      clearRows();
      if (!props.projectId) return;
      await run(async (turn) => {
        const values = await api.sqlMetadataProviders(props.projectId);
        if (turn !== serial) return;
        providers.value = values;
        const stored = props.fileId && readWorkspaceDraft(savedSelectionKey(), props.identity);
        const provider = values.find(item => item.serviceId === stored?.serviceId) || (values.length === 1 ? values[0] : null);
        if (provider) {
          serviceId.value = provider.serviceId;
          await fetchAssets(turn, false);
          if (stored?.serviceId !== provider.serviceId) return;
          // Restore identifiers only after the current user's authorized directory confirms them.
          while (turn === serial && stored?.assetRef && assetsMore.value && !assets.value.some(item => item.assetRef === stored.assetRef)) await fetchAssets(turn, true);
          if (turn !== serial || !assets.value.some(item => item.assetRef === stored?.assetRef)) return;
          assetRef.value = stored.assetRef;
          if (!await createContext(turn, {})) return;
          namespaceSession.bind(scopeOf(context.value));
          await fetchNamespaces(turn, false);
          while (turn === serial && stored.namespace && namespacesMore.value && !namespaces.value.some(item => namespaceKey(item) === stored.namespace)) await fetchNamespaces(turn, true);
          if (turn !== serial) return;
          const namespace = namespaces.value.find(item => namespaceKey(item) === stored.namespace);
          if (stored.namespace && !namespace) {
            bind(null);
            throw new Error('原数据库或 Schema 已不可用，请重新选择数据源。');
          }
          if (namespace) {
            selectedNamespace.value = stored.namespace;
            if (!await createContext(turn, namespace)) return;
          }
          if(navigationOpen.value)await fetchTables(turn, 1);
        }
      });
    }
    async function fetchAssets(turn, more) {
      const page = more ? assetPage + 1 : 1;
      const result = await api.sqlMetadataAssets(
        props.projectId,
        serviceId.value,
        page,
        more ? assetSnapshot : undefined
      );
      if (turn !== serial) return;
      if (result.metadata?.status !== "SUCCEEDED") throw new Error("授权数据源目录不可用");
      assets.value = more ? [...assets.value, ...result.metadata.items] : result.metadata.items;
      assetPage = page;
      assetSnapshot = result.metadata.snapshotId;
      assetsMore.value = result.metadata.hasMore;
    }
    async function chooseService() {
      forgetSelection();
      serial++;
      bind(null);
      namespaceSession.bind(null);
      assetRef.value = "";
      assets.value = [];
      namespaces.value = [];
        namespacesLoaded.value = false;
      selectedNamespace.value = "";
      if (serviceId.value) await run((turn) => fetchAssets(turn, false));
    }
    async function loadAssets(more) {
      await run((turn) => fetchAssets(turn, more));
    }
    async function createContext(turn, namespace) {
      const result = await api.createSqlMetadataContext(props.projectId, {
        purpose: "QUERY",
        targetDialect: props.dialect,
        bindings: [
          { serviceId: serviceId.value, assetRef: assetRef.value, role: "SOURCE", ...namespace },
        ],
      });
      if (turn !== serial) return false;
      bind(result);
      return true;
    }
    async function chooseAsset() {
      forgetSelection();
      serial++;
      bind(null);
      namespaceSession.bind(null);
      namespaces.value = [];
        namespacesLoaded.value = false;
      selectedNamespace.value = "";
      query.value = "";
      submittedQuery.value = "";
      if (!assetRef.value) return;
      await run(async (turn) => {
        if (await createContext(turn, {})) {
          namespaceSession.bind(scopeOf(context.value));
          await fetchNamespaces(turn, false);
          if(navigationOpen.value)await fetchTables(turn, 1);
          if (turn === serial) rememberSelection();
        }
      });
    }
    async function fetchNamespaces(turn, more) {
      const page = more ? namespacePage + 1 : 1;
      const result = await namespaceSession.read({
        operation: "LIST_NAMESPACES",
        page,
        pageSize: 50,
        includeColumns: false,
      });
      if (turn !== serial) return;
      namespaces.value = more ? [...namespaces.value, ...result.items] : result.items;
      namespacesLoaded.value = true;
      namespacePage = page;
      namespacesMore.value = result.hasMore;
    }
    async function loadNamespaces(more) {
      await run((turn) => fetchNamespaces(turn, more));
    }
    async function chooseNamespace() {
      const namespace =
        namespaces.value.find((item) => namespaceKey(item) === selectedNamespace.value) || {};
      serial++;
      bind(null);
      await run(async (turn) => {
        if (await createContext(turn, namespace)) { if(navigationOpen.value)await fetchTables(turn, 1); if (turn === serial) rememberSelection(); }
      });
    }
    async function fetchTables(turn, page) {
      const args = {
        operation: "SEARCH",
        page,
        pageSize: tablePageSize.value,
        includeColumns: false,
      };
      if (submittedQuery.value) args.query = submittedQuery.value;
      const result = await session.read(args);
      if (turn !== serial) return;
      tables.value = result.items;
      tablesLoaded = true;
      tablePage.value = page;
      tablesMore.value = result.hasMore;
      total.value = result.totalMatched;
      fields.value = {};
      expanded.value = {};
      if (tableList.value) tableList.value.scrollTop = 0;
    }
    async function loadTables(page = 1) {
      if (context.value && !busy.value) await run((turn) => fetchTables(turn, page));
    }
    async function toggleNavigation(){
      navigationOpen.value=!navigationOpen.value;
      if(navigationOpen.value && context.value && !tablesLoaded)await loadTables();
    }
    async function searchTables() {
      if (busy.value) return;
      submittedQuery.value = query.value.trim();
      await loadTables();
    }
    async function expand(table) {
      if (expanded.value[table.tableRef]) {
        expanded.value = { ...expanded.value, [table.tableRef]: false };
        return;
      }
      await run(async (turn) => {
        const args = { operation: "DESCRIBE", tableName: table.tableName, page: 1, pageSize: 1 };
        if (table.database != null) args.database = table.database;
        if (table.schema != null) args.schema = table.schema;
        const result = await session.read(args);
        if (turn !== serial) return;
        fields.value = { ...fields.value, [table.tableRef]: result.items[0]?.columns || [] };
        expanded.value = { ...expanded.value, [table.tableRef]: true };
      });
    }
    async function refresh() {
      if (context.value) {
        session.invalidate();
        namespaceSession.invalidate();
        await run(async (turn) => {
          await fetchNamespaces(turn, false);
          while (turn === serial && selectedNamespace.value && namespacesMore.value
              && !namespaces.value.some(item=>namespaceKey(item)===selectedNamespace.value)) await fetchNamespaces(turn, true);
          if (turn !== serial) return;
          if (selectedNamespace.value && !namespaces.value.some(item=>namespaceKey(item)===selectedNamespace.value)) {
            selectedNamespace.value='';bind(null);forgetSelection();
            throw new Error('所选数据库或 Schema 已不可用，请重新选择数据源。');
          }
          if(navigationOpen.value)await fetchTables(turn, 1);
        });
      } else if (serviceId.value) await loadAssets(false);
      else await initialize();
    }
    async function insert(table, column) {
      if (!active || busy.value) return;
      await run(async (turn) => {
        await session.authorize();
        if (turn === serial && active)
          emit(
            "insert",
            column
              ? quoteSqlIdentifier(column.name, props.dialect)
              : qualifiedSqlTable(table, props.dialect)
          );
      });
    }
    async function complete(source, position, dialect, cancelled) {
      if (!context.value || !active) return [];
      const turn = serial;
      try {
        return await schemaSuggestions({
          source,
          position,
          dialect,
          session,
          isCancelled: () => turn !== serial || !active || cancelled?.(),
        });
      } catch (ex) {
        if (turn === serial && !(ex instanceof StaleMetadataRequest))
          error.value = ex.message || "元数据需要重新验证";
        return [];
      }
    }
    function suspend() {
      if (!active) return;
      serial++;
      active = false;
      busy.value = false;
      session.suspend();
      namespaceSession.suspend();
    }
    function resume() {
      if (active) return;
      active = true;
      if(!context.value && serviceId.value && assetRef.value){
        void run(async(turn)=>{
          // Rebuild the all-authorized directory before restoring an interrupted namespace selection.
          const selected=selectedNamespace.value;
          if(!await createContext(turn,{}))return;
          namespaceSession.bind(scopeOf(context.value));
          await fetchNamespaces(turn,false);
          while(turn===serial && selected && namespacesMore.value && !namespaces.value.some(n=>namespaceKey(n)===selected))await fetchNamespaces(turn,true);
          if(turn!==serial || !active)return;
          const namespace=namespaces.value.find(n=>namespaceKey(n)===selected);
          if(selected&&!namespace){bind(null);throw new Error('所选数据库或 Schema 已不可用，请重新选择数据源。');}
          if(namespace && !await createContext(turn,namespace))return;
          if(navigationOpen.value)await fetchTables(turn,1);
          if(turn===serial)rememberSelection();
        });return;
      }
      if (context.value)
        void run(async (turn) => {
          await session.authorize();
          await namespaceSession.authorize();
          if(turn!==serial || !active)return;
          if(!namespacesLoaded.value)await fetchNamespaces(turn,false);
          if(turn===serial && navigationOpen.value && !tablesLoaded)await fetchTables(turn,1);
        });
    }
    function visibility() {
      if (document.hidden) suspend();
      else resume();
    }
    window.addEventListener("blur", suspend);
    window.addEventListener("focus", resume);
    document.addEventListener("visibilitychange", visibility);
    watch([() => props.projectId, () => props.fileId, () => JSON.stringify(props.identity || {})], initialize, {
      immediate: true,
    });
    onDeactivated(suspend);
    onActivated(() => {
      if (!active) resume();
    });
    onBeforeUnmount(() => {
      serial++;
      session.bind(null);
      namespaceSession.bind(null);
      window.removeEventListener("blur", suspend);
      window.removeEventListener("focus", resume);
      document.removeEventListener("visibilitychange", visibility);
    });
    function tableKey(table) {
      const binding = context.value?.bindings?.[0];
      return JSON.stringify([
        binding?.serviceId,
        binding?.assetRef,
        table.database ?? "",
        table.schema ?? "",
        table.tableName,
      ]);
    }
    function isSelected(table) {
      return selectedTables.value.some((item) => item.key === tableKey(table));
    }
    function removeSelection(key) {
      selectedTables.value = selectedTables.value.filter((item) => item.key !== key);
    }
    async function toggleSelection(table) {
      const key = tableKey(table);
      if (isSelected(table)) {
        removeSelection(key);
        return;
      }
      if (busy.value) return;
      await run(async (turn) => {
        if (selectedTables.value.length >= 16) throw new Error("单次最多选择 16 张表");
        const binding = context.value.bindings[0];
        const sources = new Set(
          selectedTables.value.map((item) => JSON.stringify([item.serviceId, item.assetRef]))
        );
        sources.add(JSON.stringify([binding.serviceId, binding.assetRef]));
        if (sources.size > 8) throw new Error("单次最多选择 8 个数据源");
        const args = { operation: "DESCRIBE", tableName: table.tableName, page: 1, pageSize: 1 };
        if (table.database != null) args.database = table.database;
        if (table.schema != null) args.schema = table.schema;
        const result = await session.read(args);
        if (turn !== serial) return;
        const described = result.items?.[0];
        if (
          described?.tableName !== table.tableName ||
          (table.database != null && described.database !== table.database) ||
          (table.schema != null && described.schema !== table.schema) ||
          !described.columns?.length
        )
          throw new Error("无法确认所选表的可见结构");
        const asset = assets.value.find((item) => item.assetRef === binding.assetRef);
        selectedTables.value = [
          ...selectedTables.value,
          {
            key,
            serviceId: binding.serviceId,
            assetRef: binding.assetRef,
            label: [
              asset?.displayName || asset?.name || binding.assetRef,
              table.database,
              table.schema,
              table.tableName,
            ]
              .filter(Boolean)
              .join(" / "),
            discoveryId: context.value.discoveryId,
            bindingId: binding.bindingId,
            expectedSnapshotId: session.snapshot,
            table: { tableName: table.tableName, database: table.database, schema: table.schema },
          },
        ];
      });
    }
    function codingSelection() {
      if (!selectedTables.value.length) return null;
      const groups = new Map();
      for (const item of selectedTables.value) {
        const key = JSON.stringify([item.discoveryId, item.bindingId, item.expectedSnapshotId]);
        if (!groups.has(key))
          groups.set(key, {
            discoveryId: item.discoveryId,
            bindingId: item.bindingId,
            expectedSnapshotId: item.expectedSnapshotId,
            tables: [],
          });
        groups.get(key).tables.push(item.table);
      }
      return { sources: [...groups.values()] };
    }

    // Explicit user action only; Runtime revalidates persisted source identity and snapshot.
    async function referenceEvidence(table) {
      if (props.locked || busy.value || !active || !context.value) return false;
      let accepted=false;
      await run(async turn=>{
        if (!table?.discoveryId || !table.bindingId || !table.expectedSnapshotId || !table.tableName)
          throw new Error('此历史证据缺少完整身份，请重新探索。');
        const original=await api.sqlMetadataContext(props.projectId,table.discoveryId);
        if(turn!==serial)return;
        const binding=original.bindings?.find(item=>item.bindingId===table.bindingId), current=context.value.bindings[0];
        if(!binding || binding.serviceId!==current.serviceId || binding.assetRef!==current.assetRef
          || ['database','schema'].some(key=>current[key]!=null && current[key]!==table[key]))
          throw new Error('证据不属于当前数据源或数据库，请切回对应上下文后引用。');
        const args={operation:'DESCRIBE',tableName:table.tableName,expectedSnapshotId:table.expectedSnapshotId,page:1,pageSize:1};
        for(const key of ['database','schema'])if(table[key]!=null)args[key]=table[key];
        const response=await api.sqlMetadataOperation(props.projectId,table.discoveryId,table.bindingId,args);
        if(turn!==serial)return;
        const metadata=response?.metadata,described=metadata?.items?.[0];
        if(metadata?.status!=='SUCCEEDED' || metadata.doesNotExecuteSql!==true || metadata.snapshotId!==table.expectedSnapshotId
          || metadata.items?.length!==1 || !described?.columns?.length
          || ['tableName','tableRef','database','schema'].some(key=>table[key]!=null && table[key]!==described[key]))
          throw new Error('证据快照或可见字段已变化，请重新探索。');
        const key=tableKey(table);
        if(!selectedTables.value.some(item=>item.key===key) && selectedTables.value.length>=16)throw new Error('单次最多选择 16 张表');
        const sources=new Set(selectedTables.value.map(item=>JSON.stringify([item.serviceId,item.assetRef])));
        sources.add(JSON.stringify([binding.serviceId,binding.assetRef]));
        if(sources.size>8)throw new Error('单次最多选择 8 个数据源');
        selectedTables.value=[...selectedTables.value.filter(item=>item.key!==key),{key,serviceId:binding.serviceId,assetRef:binding.assetRef,
            label:[assetOptions.value.find(item=>item.value===binding.assetRef)?.label,table.database,table.schema,table.tableName].filter(Boolean).join(' / '),
            discoveryId:table.discoveryId,bindingId:binding.bindingId,expectedSnapshotId:table.expectedSnapshotId,
            table:{tableName:table.tableName,database:table.database,schema:table.schema}}];
        accepted=true;
      });
      return accepted;
    }

    // During restoration the first binding can still cover all namespaces.
    // Publish it only after the selected database and permissions are confirmed.
    function assistantContext() {
      return !busy.value && !error.value ? context.value?.discoveryId || null : null;
    }
    function bindingPending() {
      return busy.value || Boolean(assetRef.value && !assistantContext());
    }
    exposeComponent({ complete, codingSelection, referenceEvidence, assistantContext, bindingPending });
    return {
      ref,
      namespaceKey,
      navigationOpen,toggleNavigation,
      emit,
      providers,
      assetOptions, namespaceOptions, namespaceLabel,
      serviceId,
      assets,
      assetRef,
      namespaces, namespacesLoaded,
      selectedNamespace,
      context,
      sourceDialect,
      tables,
      fields,
      expanded,
      busy,
      error,
      query,
      total,
      tablesMore,
      tablePage,
      assetsMore,
      namespacesMore,
      selectedTables,
      tablePageSize,
      tableList,
      tablePages,
      chooseService,
      loadAssets,
      chooseAsset,
      loadNamespaces,
      chooseNamespace,
      loadTables,
      searchTables,
      expand,
      refresh,
      insert,
      isSelected,
      removeSelection,
      toggleSelection,
    };
  },
});
