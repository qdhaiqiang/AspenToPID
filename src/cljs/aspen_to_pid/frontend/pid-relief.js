/* Unreviewed relief candidates are separate from Aspen material streams. */
const {customerVectorPrimitives} = require('./customer-vector.js');
const {symbols} = require('./customer-symbols-v2.js');
const {outlinePoint} = require('./equipment-control-anchor.js');

const safety = symbols.find(s=>s.file===1 && s.name==='安全阀');
function layoutRelief(utility, unit, findSpace) {
  if (!safety?.geometry) throw Error('客户安全阀图例不可用');
  const offset=utility.valve_offset;
  const valve={x:unit.x+offset.x,y:unit.y+offset.y};
  const outlet=utility.position || findSpace(valve.x-300,valve.y-26,176,52,`relief:${utility.id}`,[],85);
  let tap=outlinePoint(unit,utility.tap);
  // For a top tap, a cut through the widest part of a tower can intersect
  // only its lower bulb. Do not depict that point as a top connection.
  if (tap && utility.tap?.side==='top') {
    const points=(unit.data?.engineeringGeometry?.paths || []).flat()
      .filter(p=>Array.isArray(p) && Number.isFinite(p[1]));
    const ys=points.map(p=>p[1]);
    if (!ys.length || tap.y>unit.y+Math.min(...ys)+(Math.max(...ys)-Math.min(...ys))*.25) tap=null;
  }
  const primitives=customerVectorPrimitives(safety.geometry,'#a66e24');
  const valveId=`pid-relief:${utility.id}`,outletId=`pid-util:${utility.id}`;
  const valveNode={id:valveId,x:valve.x,y:valve.y,width:90,height:70,shape:'rect',
    markup:[{tagName:'rect',selector:'hit'},{tagName:'rect',selector:'mask'},
      ...primitives.map((p,i)=>({tagName:p.tagName,selector:`vector${i}`})),{tagName:'text',selector:'tag'}],
    attrs:{hit:{x:0,y:0,width:90,height:70,fill:'transparent',stroke:'none',pointerEvents:'all'},
      mask:{x:10,y:2,width:55,height:64,fill:'#fff',stroke:'none',pointerEvents:'none'},
      ...Object.fromEntries(primitives.map((p,i)=>[`vector${i}`,{...p.attrs,transform:'translate(-35 -3)',pointerEvents:'none'}])),
      tag:{text:utility.tag || '安全阀候选',refX:112,refY:24,textVerticalAnchor:'middle',fill:'#a66e24',fontSize:15,textAnchor:'middle',pointerEvents:'none'}},
    data:{entityKind:'pid-relief',entityId:utility.id,unitId:utility.unit_id,valveOffset:offset,customerVector:safety.geometry}};
  const outletNode={id:outletId,x:outlet.x,y:outlet.y,width:176,height:52,shape:'rect',
    markup:[{tagName:'rect',selector:'hit'},{tagName:'rect',selector:'body'},
      {tagName:'text',selector:'code'},{tagName:'text',selector:'status'}],
    attrs:{hit:{x:0,y:0,width:176,height:52,fill:'transparent',stroke:'none',pointerEvents:'all'},
      body:{x:0,y:0,width:176,height:52,fill:'#fff',stroke:'#a66e24',strokeWidth:1.4,strokeDasharray:'4 3',pointerEvents:'none'},
      code:{text:utility.destination || '泄放去向待定',refX:'50%',refY:14,textVerticalAnchor:'middle',fill:'#a66e24',fontSize:15,textAnchor:'middle',pointerEvents:'none'},
      status:{text:'候选 · 待审核',refX:'50%',refY:37,textVerticalAnchor:'middle',fill:'#6b7d8c',fontSize:15,textAnchor:'middle',pointerEvents:'none'}},
    data:{entityKind:'pid-utility',entityId:utility.id,unitId:utility.unit_id}};
  const anchor=(dx,dy)=>({cell:valveId,anchor:{name:'center',args:{dx,dy}},connectionPoint:{name:'anchor'}});
  const attrs={line:{stroke:'#a66e24',strokeWidth:1.5,sourceMarker:null,targetMarker:{name:'classic',size:7}}};
  const common={zIndex:1,router:{name:'manhattan',args:{step:30}},connector:{name:'jumpover',args:{size:6,type:'arc'}},attrs};
  const edges=[];
  if(tap) edges.push({...common,id:`pid-relief-in:${utility.id}`,
    source:{cell:unit.id,anchor:{name:'center',args:{dx:tap.x-unit.x-unit.width/2,dy:tap.y-unit.y-unit.height/2}},connectionPoint:{name:'anchor'}},
    target:anchor(-.75,28),data:{entityKind:'pid-utility-pipe',entityId:utility.id,unitId:utility.unit_id}});
  edges.push({...common,id:`pid-relief-out:${utility.id}`,source:anchor(-29.75,-1),target:{cell:outletId},
    data:{entityKind:'pid-utility-pipe',entityId:utility.id,unitId:utility.unit_id}});
  return {nodes:[valveNode,outletNode],edges,missingTap:!tap};
}
function install(graph) {
  const changed=({node,options})=>{
    if(options?.pidReliefSync || node?.getData()?.entityKind!=='unit') return;
    const p=node.getPosition();
    for(const relief of graph.getNodes()) {
      const d=relief.getData();if(d?.entityKind!=='pid-relief' || d.unitId!==node.getData()?.entityId)continue;
      const next={x:p.x+d.valveOffset.x,y:p.y+d.valveOffset.y},old=relief.getPosition();
      if(Math.abs(next.x-old.x)>.05 || Math.abs(next.y-old.y)>.05) relief.position(next.x,next.y,{pidReliefSync:true});
    }
  };
  graph.on('node:change:position',changed);
  return ()=>graph.off('node:change:position',changed);
}
module.exports={layoutRelief,install};
