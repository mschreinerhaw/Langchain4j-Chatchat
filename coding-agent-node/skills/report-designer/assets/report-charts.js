(() => {
  'use strict';
  if (!window.echarts) return;

  function options(chart) {
    const base = {
      animation: false, color: ['#1a64a3', '#24a184', '#cd752d', '#6852a7', '#bf4967'],
      tooltip: { renderMode: 'richText', trigger: 'item', confine: true }
    };
    if (chart.kind === 'lock_wait_graph') {
      const ids = [...new Set(chart.edges.flatMap(edge => [edge.blocking, edge.waiting]))].sort();
      return {
        ...base, series: [{
          type: 'graph', layout: 'circular', roam: true, symbolSize: 22, edgeSymbol: ['none', 'arrow'],
          label: { show: ids.length <= 12, position: 'bottom', fontSize: 10 },
          data: ids.map(id => ({ id, name: id, value: chart.edges.filter(edge =>
            edge.blocking === id || edge.waiting === id).length })),
          links: chart.edges.map(edge => ({ source: edge.blocking, target: edge.waiting, value: edge.wait_ms })),
          lineStyle: { width: 2, opacity: 0.7 },
          emphasis: { focus: 'adjacency', label: { show: true } }
        }]
      };
    }
    if (chart.kind === 'donut') {
      return {
        ...base, legend: { type: 'scroll', bottom: 0 },
        series: [{
          type: 'pie', radius: ['36%', '62%'], center: ['50%', '45%'], label: { show: false },
          data: chart.categories.map((name, i) => ({ name, value: chart.series[0].data[i] }))
        }]
      };
    }
    const desktop = chart.categories.length > 1;
    const heatmap = chart.kind === 'heatmap';
    const axis = { type: 'category', data: chart.categories, axisLabel: { overflow: 'truncate', width: 120 } };
    const shared = {
      ...base, grid: { top: 45, left: 105, right: 38, bottom: desktop ? 76 : 50 },
      xAxis: axis,
      dataZoom: desktop ? [
        { type: 'inside', xAxisIndex: 0, filterMode: 'none', zoomOnMouseWheel: 'ctrl', moveOnMouseMove: true },
        { type: 'slider', xAxisIndex: 0, filterMode: 'none', bottom: 10 }
      ] : []
    };
    if (heatmap) {
      const points = chart.series.flatMap((row, y) => row.data.flatMap((value, x) =>
        value === null ? [] : [[x, y, value]]));
      return {
        ...shared, yAxis: { type: 'category', data: chart.series.map(row => row.name),
          axisLabel: { overflow: 'truncate', width: 95 } },
        visualMap: { min: 0, max: Math.max(1, ...points.map(point => point[2])), orient: 'horizontal',
          left: 'center', top: 0, inRange: { color: ['#dbeaf9', '#1d5287'] } },
        series: [{ type: 'heatmap', data: points }]
      };
    }
    return {
      ...shared, tooltip: { ...base.tooltip, trigger: 'axis' },
      yAxis: { type: 'value', minInterval: 1 },
      legend: { type: 'scroll', top: 0 },
      series: chart.series.map(({ name, data }) => ({
        name, type: chart.kind === 'line' ? 'line' : 'bar', data,
        ...(chart.kind === 'stacked_bar' ? { stack: 'total' } : {})
      }))
    };
  }

  function bindGraph(element, chart) {
    const graph = element.closest('.report-graph');
    const filter = graph.querySelector('[data-graph-filter]');
    const details = graph.querySelector('[data-graph-selection]');
    const rows = Array.from(graph.querySelectorAll('[data-blocking]'));
    function select(id) {
      filter.value = id;
      chart.dispatchAction({ type: 'downplay' });
      if (id) chart.dispatchAction({ type: 'highlight', name: id });
      let selected = 0;
      for (const row of rows) {
        row.hidden = Boolean(id && row.dataset.blocking !== id && row.dataset.waiting !== id);
        if (!row.hidden) selected++;
      }
      details.textContent = id ? id + ' | ' + selected + ' 条关联关系' : '';
    }
    filter.addEventListener('change', () => select(filter.value));
    chart.on('click', params => {
      if (params.dataType === 'node') select(params.data.id);
    });
    return filter;
  }

  const instances = [];
  const reports = [];
  const groups = new Set();
  for (const element of document.querySelectorAll('[data-report-chart]')) {
    const report = JSON.parse(element.dataset.reportChart);
    const chart = window.echarts.init(element, null, { renderer: 'svg' });
    chart.setOption(options(report));
    const filter = report.kind === 'lock_wait_graph' ? bindGraph(element, chart) : null;
    const labels = report.kind === 'donut' ? report.categories : (report.series || []).map(row => row.name);
    if (report.group) {
      chart.group = 'report-' + report.group;
      groups.add(chart.group);
    }
    instances.push(chart);
    reports.push({ chart, filter, labels });
  }

  window.runtimeReportViewState = () => reports.slice(0, 64).flatMap(({chart, filter, labels}, chartIndex) => {
    const config = chart.getOption();
    const range = config.dataZoom?.[0];
    const transaction = filter?.value || null;
    const selected = config.legend?.[0]?.selected || {};
    const hidden = labels.flatMap((name, index) => selected[name] === false ? [index] : []);
    const zoomed = range && range.start < range.end && (range.start > 0 || range.end < 100);
    return zoomed || hidden.length || transaction
      ? [{chartIndex, start:zoomed ? range.start : null, end:zoomed ? range.end : null, hidden, transaction}]
      : [];
  });

  window.runtimeReportApplyViewState = states => {
    for (const {chartIndex, start, end, hidden, transaction} of states) {
      const entry = reports[chartIndex];
      if (!entry) throw Error('Archived chart index is unavailable');
      const {chart, filter, labels} = entry;
      if (start != null) {
        if (!chart.getOption().dataZoom?.length) throw Error('Archived chart cannot be zoomed');
        chart.dispatchAction({type:'dataZoom', start, end});
      }
      for (const index of hidden || []) {
        if (index >= labels.length) throw Error('Archived legend index is unavailable');
        chart.dispatchAction({type:'legendUnSelect', name:labels[index]});
      }
      if (transaction != null) {
        if (!filter || !Array.from(filter.options).some(option => option.value === transaction))
          throw Error('Archived graph transaction is unavailable');
        filter.value = transaction;
        filter.dispatchEvent(new Event('change'));
      }
    }
  };
  for (const group of groups) window.echarts.connect(group);
  if ('ResizeObserver' in window) {
    const resize = new ResizeObserver(entries => {
      for (const entry of entries) window.echarts.getInstanceByDom(entry.target)?.resize();
    });
    for (const chart of instances) resize.observe(chart.getDom());
  }
  window.addEventListener('beforeprint', () => {
    for (const chart of instances) chart.resize();
  });
})();
