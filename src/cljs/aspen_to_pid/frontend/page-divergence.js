// Page cases are independent snapshots. Report differences without treating matching IDs as synchronization.
function canonical(value) {
  if (Array.isArray(value)) {
    const result = value.map(canonical);
    return result.every(item => item && typeof item === 'object' && typeof item.id === 'string')
      ? result.sort((a,b) => a.id.localeCompare(b.id)) : result;
  }
  if (value && typeof value === 'object')
    return Object.fromEntries(Object.keys(value).sort().map(key => [key,canonical(value[key])]));
  return value;
}
function processData(model) {
  const { drawing_rules, engineering_basis, ...process } = model;
  return canonical(process);
}
function differingPages(book, pageModels = null) {
  const pages = book?.sheets || [], active = pages.find(page => page.id === book.active_id);
  const current = active?.snapshot?.case;
  if (!current?.case_id) return [];
  const expected = JSON.stringify(processData(current));
  const sameModel = page => !pageModels || !Object.hasOwn(pageModels, active.id) || !Object.hasOwn(pageModels, page.id) ||
    pageModels[active.id] === pageModels[page.id];
  return pages.filter(page => page.id !== active.id && sameModel(page) && page.snapshot?.case?.case_id === current.case_id &&
      JSON.stringify(processData(page.snapshot.case)) !== expected)
    .map(page => ({id:page.id,title:page.title,kind:page.kind}));
}

// Read-only details: match engineering objects by stable ID, not by array position.
function pageDifferences(book, pageId, limit = 20) {
  const pages=book?.sheets || [];
  const current=pages.find(page=>page.id===book.active_id)?.snapshot?.case;
  const other=pages.find(page=>page.id===pageId)?.snapshot?.case;
  if (!current?.case_id || current.case_id!==other?.case_id) return {items:[],truncated:false};
  const items=[]; let truncated=false;
  const add=(path,before,after,beforePresent,afterPresent)=>{
    if(items.length>=limit){truncated=true;return;}
    items.push({path,before:beforePresent?before:null,after:afterPresent?after:null,before_present:beforePresent,after_present:afterPresent});
  };
  const walk=(a,b,path,ap=true,bp=true)=>{
    if(truncated || (ap && bp && JSON.stringify(a)===JSON.stringify(b)))return;
    if(ap && bp && Array.isArray(a) && Array.isArray(b) &&
       [...a,...b].every(item=>item && typeof item==='object' && typeof item.id==='string')) {
      const aa=new Map(a.map(item=>[item.id,item])),bb=new Map(b.map(item=>[item.id,item]));
      for(const id of [...new Set([...aa.keys(),...bb.keys()])].sort())
        walk(aa.get(id),bb.get(id),`${path}[id=${id}]`,aa.has(id),bb.has(id));
    } else if(ap && bp && a && b && typeof a==='object' && typeof b==='object' && !Array.isArray(a) && !Array.isArray(b)) {
      for(const key of [...new Set([...Object.keys(a),...Object.keys(b)])].sort())
        walk(a[key],b[key],`${path}/${key}`,Object.hasOwn(a,key),Object.hasOwn(b,key));
    } else add(path || '/',a,b,ap,bp);
  };
  walk(processData(current),processData(other),'');
  return {items,truncated};
}
module.exports = { differingPages, pageDifferences };
