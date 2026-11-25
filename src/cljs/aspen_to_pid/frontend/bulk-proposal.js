/* Selected-device layout proposals are drawing changes, never process edits. */
const {arrange} = require('./bulk-layout.js');
function operation(text) {
  if (typeof text !== 'string' || text.length > 300) return null;
  const move=text.trim().match(/^(?:请\s*)?(?:把|将)?\s*(?:当前)?(?:框选|选中)(?:的)?设备\s*(?:同时|整体)\s*(?:向|往)(上|下|左|右)\s*(?:移动|挪动|挪|移)\s*([1-9]\d{0,4})\s*(?:个)?(?:画布单位|像素)?\s*[。！!]?$/u);
  if(move && Number(move[2])<=10000)return `translate-${{上:'up',下:'down',左:'left',右:'right'}[move[1]]}-${Number(move[2])}`;
  const m = text.trim().match(/^(?:请\s*)?(?:把|将)?\s*(?:当前)?(?:框选|选中)(?:的)?设备\s*(?:进行|按)?\s*(左对齐|顶部对齐|水平等间距|垂直等间距)\s*[。！!]?$/u);
  return m ? {'左对齐':'align-left','顶部对齐':'align-top','水平等间距':'space-horizontal','垂直等间距':'space-vertical'}[m[1]] : null;
}
function propose(text, model, ids, positions, sizes) {
  const arrangement=operation(text); if(!arrangement) return null;
  if(!Array.isArray(ids) || ids.some(id=>typeof id!=='string') || new Set(ids).size!==ids.length) throw Error('设备选择无效，请重新框选。');
  if(ids.length>200)throw Error('单次排列最多选择 200 台设备。');
  ids=[...ids].sort();
  const valid=new Set((model?.units||[]).map(u=>u.id));
  if(ids.some(id=>!valid.has(id)))throw Error('选中的设备已发生变化，请重新框选。');
  const move=arrangement.match(/^translate-(up|down|left|right)-(\d+)$/),before={},dimensions={};
  let after;
  if(move){
    if(ids.length<2)throw Error('请至少选择两台不同设备。');
    const distance=Number(move[2]),dx=move[1]==='left'?-distance:move[1]==='right'?distance:0,dy=move[1]==='up'?-distance:move[1]==='down'?distance:0;
    after={};for(const id of ids){const key=`unit:${id}`,p=positions?.[key],s=sizes?.[key];
      if(!p||!s||![p.x,p.y,s.width,s.height].every(Number.isFinite))throw Error('设备位置尚未测量，请等待画布完成布局。');
      after[key]={x:p.x+dx,y:p.y+dy};}
  }else after=arrange(ids,positions||{},sizes||{},arrangement);
  for(const id of ids){const key=`unit:${id}`;before[key]={...positions[key]};dimensions[key]={...sizes[key]};
    if(![after[key].x,after[key].y].every(v=>Number.isFinite(v)&&Math.abs(v)<=1e6))throw Error('排列后坐标超出范围。');}
  if(ids.every(id=>{const key=`unit:${id}`;return before[key].x===after[key].x&&before[key].y===after[key].y}))throw Error('选中设备已经处于该排列状态。');
  return {operation:'arrange',kind:'bulk-unit',id:'所选设备',ids,arrangement,before,after,dimensions};
}
function describe(arrangement){const move=arrangement?.match(/^translate-(up|down|left|right)-(\d+)$/);
  return move?`整体向${{up:'上',down:'下',left:'左',right:'右'}[move[1]]}移动 ${move[2]} 画布单位`:
    ({'align-left':'左对齐','align-top':'顶部对齐','space-horizontal':'水平等间距','space-vertical':'垂直等间距'}[arrangement]||'未知操作');}
module.exports={operation,propose,describe};
