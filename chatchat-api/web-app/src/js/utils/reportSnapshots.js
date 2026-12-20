// Runs inside the sandboxed report frame. Keep unmarked figures and the archive intact.
(() => {
  function start() {
    for (const image of document.querySelectorAll('img[alt], img[data-chart-fallback]')) {
      if (!image.hasAttribute('data-chart-fallback') &&
          !/(静态版|静态快照|static (version|snapshot)|fallback image)/i.test(image.alt)) continue;
      const block = image.previousElementSibling;
      if (!block || image.closest('details,picture,figure')) continue;
      let disclosure;
      function update() {
        const charts = block.matches('[_echarts_instance_]') ? [block] :
          block.querySelectorAll('[_echarts_instance_]');
        const chart = charts.length === 1 && charts[0];
        const surface = chart && chart.querySelector('canvas,svg');
        const ready = surface && surface.getBoundingClientRect().width > 0 &&
          surface.getBoundingClientRect().height > 0 && getComputedStyle(surface).visibility === 'visible';
        if (ready && !disclosure && image.getBoundingClientRect().height > 0) {
          disclosure = document.createElement('details');
          const summary = document.createElement('summary');
          summary.textContent = '查看静态图';
          summary.style.cursor = 'pointer';
          disclosure.append(summary);
          image.before(disclosure);
          disclosure.append(image);
        } else if (!ready && disclosure) {
          disclosure.replaceWith(image);
          disclosure = null;
        }
      }
      image.addEventListener('load', update);
      if (typeof ResizeObserver !== 'undefined') new ResizeObserver(update).observe(block);
      new MutationObserver(update).observe(block, {childList:true, subtree:true,
        attributes:true, attributeFilter:['_echarts_instance_']});
      update();
    }
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
  else start();
})();
