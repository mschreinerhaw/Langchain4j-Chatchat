function colorReportText(pattern) {
  const skip = 'script,style,noscript,pre,code,kbd,samp,textarea,select,svg,math,canvas,a,[contenteditable],[data-report-number]';

  function paint(node) {
    const parent = node.parentElement;
    if (!parent || parent.closest(skip)) return;
    const text = node.data;
    // Chart verification is asynchronous. Only dim the confirmed success state.
    if (parent.matches('figure > footer > output[id^="validation-"]')) {
      parent.toggleAttribute('data-binding-verified', text.trim() === '数据绑定已核对');
      return;
    }
    let start = 0;
    const fragment = document.createDocumentFragment();
    for (const match of text.matchAll(pattern)) {
      if (match.index > start) fragment.append(text.slice(start, match.index));
      const span = document.createElement('span');
      span.dataset.reportNumber = '';
      span.className = '+＋'.includes(match[1]) ? 'report-plus' : 'report-minus';
      span.textContent = match[0];
      fragment.append(span);
      start = match.index + match[0].length;
    }
    if (start) {
      if (start < text.length) fragment.append(text.slice(start));
      node.replaceWith(fragment);
    }
  }

  function scan(root) {
    if (root.nodeType === 3) return paint(root);
    if (root.nodeType !== 1 || root.closest(skip)) return;
    const walker = document.createTreeWalker(root, 4);
    const nodes = [];
    while (walker.nextNode()) nodes.push(walker.currentNode);
    nodes.forEach(paint);
  }

  // Async report data and filtering can replace table rows after initial render.
  const observer = new MutationObserver(records => {
    const changed = new Set();
    for (const record of records) {
      if (record.type === 'characterData') changed.add(record.target);
      else for (const node of record.addedNodes) changed.add(node);
    }
    observer.disconnect();
    for (const node of changed) if (document.body.contains(node)) scan(node);
    watch();
  });
  function watch() {
    observer.observe(document.body, {childList:true, subtree:true, characterData:true});
  }
  scan(document.body);
  watch();
}
