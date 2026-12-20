(() => {
  const css = getComputedStyle(document.body);
  const color = key => css.getPropertyValue('--' + key).trim();
  const options = JSON.parse(document.getElementById('options').textContent);
  const charts = new Map();
  const observer = new ResizeObserver(entries => {
    for (const entry of entries) charts.get(entry.target).resize();
  });
  options.forEach((option, i) => {
    const node = document.getElementById('chart-' + i);
    const chart = echarts.init(node, document.body.classList.contains('dashboard') ? 'dark' : null);
    const series = [].concat(option.series || []);
    const legend = series.length > 1 && series.some(s => s.name);
    const config = {
      color: [color('accent'), color('second'), '#d8862f', '#8b70c8', '#cd526a', '#5996b2'],
      backgroundColor: 'transparent',
      textStyle: {color: color('ink'), fontFamily: css.fontFamily},
      grid: {left: 14, right: 16, top: legend ? 55 : 20, bottom: 28, containLabel: true},
      ...(legend ? {legend:{type:'scroll',textStyle:{color:color('dim')}}} : {}),
      ...option,
      animation: false
    };
    if (option.tooltip !== false) {
      config.tooltip = {trigger: 'item', ...option.tooltip, renderMode: 'richText'};
    }
    chart.setOption(config);
    charts.set(node, chart);
    observer.observe(node);
  });
})();
