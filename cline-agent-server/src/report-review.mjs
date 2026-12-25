// Advisory only. No page text is sent back, and browser assertions remain authoritative.
export function reviewReport(project,receipt){
  if(!project.path.startsWith('output/'))return;
  const reports=receipt.reports??[receipt];
  if(reports.some(r=>r.errors?.some(e=>String(e).includes('Missing selector')))){
    receipt.selectorHint='Inspect the current HTML before retrying. Use a stable existing id or data attribute. nth-of-type counts siblings of the same tag, not matches of a CSS class. Preserve the intended data assertion.';
  }
  if(!reports.some(r=>r.status==='PASSED'))return;
  const text=JSON.parse(project.input).files[project.path];
  if(typeof text!=='string'||(!text.includes('|')&&!text.includes('&lt;')))return;
  const separator=/\|\s*:?-{3,}:?\s*\|\s*:?-{3,}:?\s*\|/;
  // Skip source listings and scripts. Inspect bounded text nodes, never execute the HTML.
  let skip='';
  for(const part of text.split('<')){
    const end=part.indexOf('>');
    const tag=part.slice(0,Math.min(40,Math.max(0,end))).trim().toLowerCase().split(/\s/)[0];
    if(skip){
      if(tag!==('/'+skip))continue;
      skip='';
    }else if(['code','pre','script','style','textarea','template'].includes(tag)){
      skip=tag;
      continue;
    }
    const node=part.slice(end+1);
    if(/&lt;(strong|em|b|i|span|h[1-6]|p)&gt;[^&]{1,512}&lt;\/\1&gt;/i.test(node)){
      receipt.deliveryHint='Possible escaped formatting tags in visible text. Plain-text fields escape HTML. Remove unintended markup and check the desktop page again.';
      receipt.review=['possible_escaped_markup'];
      break;
    }
    if(separator.test(node)){
      receipt.deliveryHint='Possible raw Markdown table in HTML. Check the rendered page. If visible, use a ReportSpec table or semantic HTML and rerun desktop checks.';
      receipt.review=['possible_unrendered_table'];
      break;
    }
  }
}
