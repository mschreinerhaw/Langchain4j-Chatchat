// Advisory only. No page text is sent back, and browser assertions remain authoritative.
export function reviewReport(project,receipt){
  if(!project.path.startsWith('output/'))return;
  const reports=receipt.reports??[receipt];
  if(reports.some(r=>r.errors?.some(e=>String(e).includes('Missing selector')))){
    receipt.selectorHint='Inspect the current HTML before retrying. Use a stable existing id or data attribute. nth-of-type counts siblings of the same tag, not matches of a CSS class. Preserve the intended data assertion.';
  }
  if(!reports.some(r=>r.status==='PASSED'))return;
  const text=JSON.parse(project.input).files[project.path];
  if(!text?.includes('|'))return;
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
    if(separator.test(part.slice(end+1))){
      receipt.deliveryHint='Possible raw Markdown table in HTML. Check the rendered page. If visible, use a ReportSpec table or semantic HTML and rerun desktop checks.';
      receipt.review=['possible_unrendered_table'];
      break;
    }
  }
}
