/* Measure the same A3 frame used by print CSS before opening the print dialog. */
function checkPrintLayout(doc = document) {
  const sheets = Array.from(doc.querySelectorAll('.book-page .book-preview'));
  if (!sheets.length) return {ok:false, reason:'没有可打印的图页。'};
  const css = getComputedStyle(doc.documentElement);
  const width = css.getPropertyValue('--book-print-content-width').trim();
  const height = css.getPropertyValue('--book-print-sheet-height').trim();
  const footerHeight = css.getPropertyValue('--book-print-footer-height').trim();
  if (typeof CSS === 'undefined' || !width || !height || !footerHeight || !CSS.supports('width',width) ||
      !CSS.supports('height',height) || !CSS.supports('height',footerHeight))
    return {ok:false, reason:'打印尺寸无法确认，请刷新页面后重试。'};
  const host = doc.createElement('div');host.dataset.printPreflight='true';
  Object.assign(host.style,{position:'fixed',left:'-100000px',top:'0',visibility:'hidden',
                            pointerEvents:'none',width,height,overflow:'hidden'});
  try {
    doc.body.appendChild(host);
    const transforms=[];
    for (let i=0;i<sheets.length;i++) {
      const sheet=sheets[i].cloneNode(true);host.appendChild(sheet);
      Object.assign(sheet.style,{width:'100%',height,minHeight:'0',maxWidth:'none',aspectRatio:'auto',boxShadow:'none'});
      const footer=sheet.querySelector('.sheet-footer'),title=sheet.querySelector('.sheet-titleblock');
      const note=sheet.querySelector('.sheet-notes span');
      if (!footer || !title || !note) return {ok:false, reason:`第 ${i+1} 页图签无法检查。`};
      Object.assign(footer.style,{height:footerHeight,minHeight:footerHeight,maxHeight:footerHeight,flex:`0 0 ${footerHeight}`});
      Object.assign(title.style,{width:'min(68%, 650px)',minWidth:'400px'});note.style.overflow='hidden';
      sheet.querySelectorAll('.sheet-meta-row').forEach(row=>{row.style.fontSize='10px'});
      const targets=sheet.querySelectorAll('.sheet-header span, .sheet-notes span, .sheet-title-main strong, .sheet-title-main span, .sheet-meta-row span');
      const clipped=Array.from(targets).some(el=>el.scrollWidth>el.clientWidth+1 || el.scrollHeight>el.clientHeight+1);
      if (clipped || footer.scrollHeight>footer.clientHeight+1)
        return {ok:false, reason:`第 ${i+1} 页图签或图纸说明超出 A3 打印区域；请缩短文字后再打印。`};
      const source=sheets[i].querySelector('.book-graph');
      if (source) {
        const graph=sheet.querySelector('.book-graph');
        const svg=source.querySelector('svg.x6-graph-svg');
        const viewport=svg?.querySelector('.x6-graph-svg-viewport');
        if (!graph || !viewport || !source.clientWidth || !source.clientHeight)
          return {ok:false, reason:`第 ${i+1} 页图形尚未准备好，请稍后重试。`};
        Object.assign(graph.style,{width:'100%',height:'auto',flex:'1 1 auto'});
        const box=viewport.getBBox(),m=viewport.getCTM(),padding=20;
        if (!m || !box.width || !box.height || graph.clientWidth<=2*padding || graph.clientHeight<=2*padding)
          return {ok:false, reason:`第 ${i+1} 页图形尺寸无法确认，请重新打开图册后重试。`};
        const points=[[box.x,box.y],[box.x+box.width,box.y],[box.x,box.y+box.height],[box.x+box.width,box.y+box.height]]
          .map(([x,y])=>({x:m.a*x+m.c*y+m.e,y:m.b*x+m.d*y+m.f}));
        const xs=points.map(p=>p.x),ys=points.map(p=>p.y);
        const left=Math.min(...xs),top=Math.min(...ys),w=Math.max(...xs)-left,h=Math.max(...ys)-top;
        const scale=Math.min((graph.clientWidth-2*padding)/w,(graph.clientHeight-2*padding)/h);
        if (![left,top,w,h,scale].every(Number.isFinite) || scale<=0)
          return {ok:false, reason:`第 ${i+1} 页图形尺寸无法确认，请重新打开图册后重试。`};
        transforms.push({source,width:source.clientWidth,height:source.clientHeight,scale,
          x:(graph.clientWidth-w*scale)/2-left*scale,y:(graph.clientHeight-h*scale)/2-top*scale});
      }
      sheet.remove();
    }
    // Apply only after every page passes, and only to CSS properties used by print.
    for (const t of transforms) {
      t.source.style.setProperty('--book-source-width',`${t.width}px`);
      t.source.style.setProperty('--book-source-height',`${t.height}px`);
      t.source.style.setProperty('--book-print-scale',t.scale);
      t.source.style.setProperty('--book-print-x',`${t.x}px`);
      t.source.style.setProperty('--book-print-y',`${t.y}px`);
    }
    return {ok:true};
  } catch (_) {
    return {ok:false, reason:'打印区域检查失败，请刷新页面后重试。'};
  } finally { host.remove(); }
}
module.exports = {checkPrintLayout};
