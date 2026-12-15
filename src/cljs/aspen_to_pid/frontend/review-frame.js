// The visible sheet and the off-screen AI trial use the same title block.
function sheetInfo(sheet, model, input) {
  const title = (sheet?.title ?? model?.title ?? '').trim();
  const origin = model?.provenance?.origin;
  const source = origin === 'synthetic' ? '模拟数据' :
    origin === 'aspen' ? 'Aspen' : input?.format ? '导入数据 · ' + input.format : '';
  return {title, source, status:'草稿 · 待工程审核'};
}
function readFrame(container) {
  const sheet = container.closest?.('.drawing-sheet');
  const read = key => sheet?.querySelector('[data-review-' + key + ']')?.textContent?.trim() || '';
  return {title:read('title'), source:read('source'), status:read('status')};
}
module.exports = {sheetInfo, readFrame};
