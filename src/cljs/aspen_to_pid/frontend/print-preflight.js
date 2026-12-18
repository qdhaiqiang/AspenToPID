/* Measure the same A3 frame used by print CSS before opening the print dialog. */
const {buildSheets}=require('./print-tiles.js');
const graphs=new WeakMap();
function bindGraph(container,graph){graphs.set(container,graph);}
function checkPrintLayout(doc = document, preview=false) {
  doc.getElementById('print-output')?.remove();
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
    const output=doc.createElement('div');
    output.id='print-output';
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
        output.append(...buildSheets(sheet,source,graph,i+1,graphs.get(source)));
      } else {
        return {ok:false,reason:'第 '+(i+1)+' 页尚未生成，请先生成候选再打印。'};
      }
      if(output.childElementCount>100)return {ok:false,reason:'超过 100 幅，请拆分图册。'};
      sheet.remove();
    }
    const pages=Array.from(output.children);
    if(preview) return {ok:true,count:pages.length,minPt:Math.min(...pages.map(p=>Number(p.dataset.minPt)))};
    doc.body.appendChild(output);
    doc.defaultView.addEventListener('afterprint',()=>output.remove(),{once:true});
    return {ok:true};
  } catch (e) {
    return {ok:false, reason:'打印预检未通过。'+e.message};
  } finally { host.remove(); }
}
module.exports = {checkPrintLayout,bindGraph};
