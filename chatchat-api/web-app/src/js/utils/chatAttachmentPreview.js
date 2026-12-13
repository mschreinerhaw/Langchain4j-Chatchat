const TEXT_LIMIT = 24 * 1024;
const IMAGE_TYPES = {
  png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', webp: 'image/webp', gif: 'image/gif'
};

export async function previewChatFile(blob, extension) {
  if (Object.hasOwn(IMAGE_TYPES, extension)) {
    return { image: blob.slice(0, blob.size, IMAGE_TYPES[extension]) };
  }
  if (extension === 'xlsx' || extension === 'csv') {
    const { read, utils } = await import('xlsx');
    const input = extension === 'csv' ? await blob.slice(0, TEXT_LIMIT).text() : await blob.arrayBuffer();
    const workbook = read(input, {
      type: extension === 'csv' ? 'string' : 'array', raw: true,
      sheets: 0, sheetRows: 10, cellFormula: false
    });
    const sheet = workbook.Sheets[workbook.SheetNames[0]];
    if (!sheet?.['!ref']) return {};
    const range = utils.decode_range(sheet['!ref']);
    range.e.r = Math.min(range.e.r, range.s.r + 9);
    range.e.c = Math.min(range.e.c, range.s.c + 11);
    const rows = utils.sheet_to_json(sheet, { header: 1, defval: '', raw: false, range });
    const columns = Array.from({ length: range.e.c - range.s.c + 1 }, (_, index) => utils.encode_col(range.s.c + index));
    return { table: { columns, rows } };
  }
  if (extension === 'pdf') {
    const [{ getDocument, GlobalWorkerOptions }, { default: workerUrl }] = await Promise.all([
      import('pdfjs-dist/build/pdf.mjs'), import('pdfjs-dist/build/pdf.worker.min.mjs?url')
    ]);
    GlobalWorkerOptions.workerSrc = workerUrl;
    const task = getDocument({ data: await blob.arrayBuffer(), isEvalSupported: false, useSystemFonts: false });
    try {
      const pdf = await task.promise;
      const page = await pdf.getPage(1);
      const content = await page.getTextContent();
      return { text: content.items.map(item => (item.str || '') + (item.hasEOL ? '\n' : ' ')).join('').slice(0, TEXT_LIMIT) };
    } finally {
      await task.destroy();
    }
  }
  if (extension === 'docx') {
    const { parseAsync } = await import('docx-preview');
    const document = await parseAsync(blob, { renderAltChunks: false });
    const queue = [...(document.documentPart?.body?.children || [])].reverse();
    let text = '';
    while (queue.length && text.length < TEXT_LIMIT) {
      const element = queue.pop();
      if (element.type === 'paragraph' && text) text += '\n';
      if (element.type === 'text') text += element.text || '';
      for (let index = (element.children?.length || 0) - 1; index >= 0; index--) {
        queue.push(element.children[index]);
      }
    }
    return { text: text.slice(0, TEXT_LIMIT) };
  }
  return { text: await blob.slice(0, TEXT_LIMIT).text() };
}
