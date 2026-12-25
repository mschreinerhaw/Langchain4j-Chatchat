(() => {
  const css = getComputedStyle(document.body);
  const color = key => css.getPropertyValue('--' + key).trim();
  const options = JSON.parse(document.getElementById('options').textContent);
  const charts = new Map();
  const observer = new ResizeObserver(entries => {
    for (const entry of entries) if (entry.contentRect.width) charts.get(entry.target).resize();
  });
  const configs = new Map();
  function draw(node) {
    if (node.closest('[hidden]')) return;
    let chart = charts.get(node);
    if (!chart) {
      chart = echarts.init(node, document.body.classList.contains('dashboard') ? 'dark' : null);
      charts.set(node, chart);
      chart.setOption(configs.get(node));
      observer.observe(node);
    } else chart.resize();
  }
  options.forEach((option, i) => {
    const node = document.getElementById('chart-' + i);
    const series = [].concat(option.series || []);
    for (const index of option._signedSeries || []) {
      const item = series[index];
      if (!['line','bar','scatter','heatmap'].includes(item.type) || item.label?.formatter) continue;
      item.label = {...item.label,rich:{gain:{color:'#DC5555'},loss:{color:'#26966F'},flat:{color:'#8491A4'}},
        formatter: p => {
          const n = Array.isArray(p.value) ? p.value[item.type === 'heatmap' ? 2 : 1] : p.value;
          if (!Number.isFinite(n)) return '';
          return '{'+(n>0?'gain':n<0?'loss':'flat')+'|'+(n>0?'+':'')+n+'}';
        }};
    }
    delete option._signedSeries;
    const legend = series.length > 1 && series.some(s => s.name);
    const config = {
      color: document.body.classList.contains('financial')
        ? ['#2478E9', '#8B5CE7', '#5289BD', '#8999AC', '#94A3B8', '#AEC6DD']
        : [color('accent'), color('second'), '#d8862f', '#8b70c8', '#cd526a', '#5996b2'],
      backgroundColor: 'transparent',
      textStyle: {color: color('ink'), fontFamily: css.fontFamily},
      grid: {left: 14, right: 16, top: legend ? 55 : 20, bottom: 28, containLabel: true},
      ...(legend ? {legend:{type:'scroll',textStyle:{color:color('dim')}}} : {}),
      ...option,
      animation: false
    };
    if (document.body.classList.contains('financial')) {
      for (const axis of [config.xAxis, config.yAxis].flat().filter(Boolean)) {
        axis.axisLabel = {color: '#738098', ...axis.axisLabel};
      }
      for (const s of series) {
        s.label = {color: '#263550', ...s.label};
        if (s.type === 'gauge') {
          s.axisLabel = {color: '#738098', ...s.axisLabel};
          s.detail = {color: '#263550', ...s.detail};
        }
      }
    }
    if (option.tooltip !== false) {
      config.tooltip = {trigger: node.closest('.board') ? 'axis' : 'item', ...option.tooltip, renderMode: 'richText'};
    }
    if (node.closest('.board')) {
      for (const s of series) if (s.type === 'line') s.showSymbol = true;
    }
    configs.set(node, config);
    draw(node);
  });

  document.querySelectorAll('[role=tablist]').forEach(list => {
    const tabs = Array.from(list.children);
    function select(active) {
      for (const tab of tabs) {
        const panel = document.getElementById(tab.getAttribute('aria-controls'));
        const on = tab === active;
        tab.tabIndex = on ? 0 : -1;
        tab.setAttribute('aria-selected', String(on));
        panel.hidden = !on;
        if (on) panel.querySelectorAll('.chart').forEach(draw);
      }
    }
    tabs.forEach((tab, i) => {
      tab.onclick = () => select(tab);
      tab.onkeydown = e => {
        const next = {ArrowLeft:i-1, ArrowRight:i+1, Home:0, End:tabs.length-1}[e.key];
        if (!Number.isInteger(next)) return;
        e.preventDefault();
        const target = tabs[(next + tabs.length) % tabs.length];
        select(target);
        target.focus();
      };
    });
  });

  document.querySelectorAll('.board').forEach(board => {
    const nodes = [...board.querySelectorAll('.chart')];
    const rows = [...board.querySelectorAll('tbody tr')];
    const start = board.querySelector('[data-start]');
    const end = board.querySelector('[data-end]');
    const filters = [...board.querySelectorAll('[data-column]')];
    const cell = (row, index) => row.cells[index].dataset.raw ?? row.cells[index].textContent;
    const label = row => cell(row, board.dataset.axis);
    rows.forEach((row, i) => {
      start.add(new Option(label(row), i));
      end.add(new Option(label(row), i));
    });
    for (const f of filters) {
      f.add(new Option('全部', ''));
      const values = new Set(rows.map(row => cell(row, f.dataset.column)));
      let empty = '__empty__';
      while (values.has(empty)) empty += '_';
      for (const value of values) {
        const option = new Option(value || '（空）', value || empty);
        option.dataset.match = value;
        f.add(option);
      }
    }
    const metrics = [...board.querySelectorAll('[data-aggregate]')].map(node => {
      const {aggregate, field, digits} = node.dataset;
      const values = rows.map(row => Number(cell(row, field)));
      const format = new Intl.NumberFormat('zh-CN', {maximumFractionDigits:Number(digits)});
      const all = node.dataset.scope === 'all' ? rows.map((_, i) => i) : null;
      return indices => {
        let total = 0, count = 0, min = Infinity, max = -Infinity;
        for (const i of all || indices) {
          const value = values[i];
          if (!Number.isFinite(value)) continue;
          total += value;
          min = Math.min(min, value);
          max = Math.max(max, value);
          count++;
        }
        const value = aggregate === 'count' ? count : !count ? NaN
          : {sum:total, mean:total/count, min, max}[aggregate];
        node.textContent = Number.isFinite(value) ? format.format(value) : '—';
        if (node.dataset.direction) {
          if (value > 0) node.textContent = '+' + node.textContent;
          node.classList.toggle('flat', value === 0);
          node.classList.toggle('gain', value > 0);
          node.classList.toggle('loss', value < 0);
        }
      };
    });
    let focused = -1;
    let indices = [];
    function refresh() {
      indices = [];
      rows.forEach((row, i) => {
        row.hidden = i < +start.value || i > +end.value || (focused >= 0 && focused !== i)
          || filters.some(f => f.selectedIndex > 0 && f.selectedOptions[0].dataset.match !== cell(row, f.dataset.column));
        if (!row.hidden) indices.push(i);
      });
      board.querySelector('output').textContent = indices.length
        ? (focused >= 0 ? label(rows[focused]) + ' · ' : '') + indices.length + ' / ' + rows.length + ' 条'
        : '暂无匹配数据';
      for (const update of metrics) update(indices);
      for (const node of nodes) {
        const initial = configs.get(node);
        charts.get(node).setOption({
          xAxis: {data:indices.map(i => initial.xAxis.data[i])},
          series:initial.series.map(s => ({data:indices.map(i => s.data[i])}))
        }, {silent:true});
      }
    }
    if (nodes.length > 1) echarts.connect(nodes.map(node => charts.get(node)));
    for (const node of nodes) {
      charts.get(node).on('click', event => {
        if (event.componentType !== 'series' || !Number.isInteger(indices[event.dataIndex])) return;
        focused = focused < 0 ? indices[event.dataIndex] : -1;
        refresh();
      });
    }
    board.onchange = e => {
      if (+start.value > +end.value) {
        if (e.target === start) end.value = start.value;
        else start.value = end.value;
      }
      focused = -1;
      refresh();
    };
    const reset = () => {
      start.selectedIndex = 0;
      end.selectedIndex = rows.length - 1;
      filters.forEach(f => f.selectedIndex = 0);
      focused = -1;
      refresh();
    };
    board.querySelector('[data-reset]').onclick = reset;
    reset();
  });
})();
