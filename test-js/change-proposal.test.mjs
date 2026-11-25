import test from 'node:test';
import assert from 'node:assert/strict';
import proposal from '../src/cljs/aspen_to_pid/frontend/change-proposal.js';

test('按唯一物流名称恢复自动走线，不猜测重名或否定指令',()=>{
 const model={units:[{id:'U',name:'塔',ports:[{id:'in',direction:'in'}]}],streams:[{id:'feed',tag:'101',name:'原料',from:null,to:{unit_id:'U',port_id:'in'}}]};
 const positions={'unit:U':{x:100,y:100}},routes={'stream:feed':[{x:40,y:20}]};
 const before=structuredClone({model,positions,routes});
 const p=proposal.proposeChange('请把物流 原料 的路线恢复为自动走线。',model,positions,{}, {routes});
 assert.equal(p.id,'feed');assert.equal(p.operation,'route-reset');assert.deepEqual(p.before,routes['stream:feed']);assert.equal(p.after,null);
 assert.throws(()=>proposal.proposeChange('请不要把物流 原料 的路线恢复为自动走线。',model,positions,{}, {routes}));
 assert.throws(()=>proposal.proposeChange('把物流 原料 的路线恢复自动走线',{...model,streams:[...model.streams,{...model.streams[0],id:'other',tag:'102'}]},positions,{}, {routes}),/多个对象/);
 assert.deepEqual({model,positions,routes},before);
});

test('设备移动接受礼貌用语和句末标点，仍拒绝否定、歧义及非法距离',()=>{
 const model={units:[{id:'U1',tag:'T-101',name:'精馏塔'},{id:'U2',name:'泵'}],streams:[]};
 const positions={'unit:U1':{x:100,y:200}};
 for(const text of ['请把设备 T-101 往右移 50。','请将精馏塔向右移动 50!','请把设备 T-101 往右挪 50 个画布单位。','把设备 T-101 向右挪动 50 个像素'])
  assert.deepEqual(proposal.proposeChange(text,model,positions).after,{x:150,y:200});
 const selected=proposal.resolveSelectedTarget('请把选中的设备往右移 50。',model,{kind:'unit',id:'U1'});
 assert.deepEqual(proposal.proposeChange(selected.text,model,positions).after,{x:150,y:200});
 assert.throws(()=>proposal.proposeChange('请不要把设备 T-101 往右移 50。',model,positions));
 assert.throws(()=>proposal.proposeChange('请不要把设备 T-101 往右挪 50 个画布单位。',model,positions));
 assert.throws(()=>proposal.proposeChange('把设备 T-101 往右挪 50 毫米',model,positions));
 assert.throws(()=>proposal.proposeChange('请把设备 T-101 往右移 0。',model,positions));
 assert.throws(()=>proposal.proposeChange('请把设备 T-101 往右移 50。',{...model,units:[...model.units,{id:'U3',tag:'T-101'}]},positions));
});

test('当前选中对象必须明确且唯一，解析不改变模型或执行指令',()=>{
 const model={units:[{id:'U1',name:'塔'},{id:'U2',name:'泵'}],streams:[{id:'S1',name:'进料'}]},copy=structuredClone(model);
 const expanded=proposal.resolveSelectedTarget('把选中的设备向右移动 50',model,{kind:'unit',id:'U1'});
 assert.deepEqual(expanded,{text:'把设备 U1向右移动 50',selection:{kind:'unit',id:'U1'}});
 assert.equal(proposal.proposeChange(expanded.text,model,{'unit:U1':{x:1,y:2}}).id,'U1');
 assert.deepEqual(proposal.resolveSelectedTarget('把设备 U1 向右移动 50',model,null),{text:'把设备 U1 向右移动 50',selection:null});
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的设备向右移动 50',model,null),/先选中/);
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的设备向右移动 50',model,{kind:'unit',id:'U1'},['U1','U2']),/多个设备/);
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的物流折点设为 2,3',model,{kind:'unit',id:'U1'}),/先选中/);
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的设备向选中的设备移动',model,{kind:'unit',id:'U1'}),/只引用一次/);
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的设备向右移动 50',model,{kind:'unit',id:'missing'}),/已不存在/);
 assert.deepEqual(model,copy);
});

test('选中的图面文字或线条按真实类型解析，不能误指其他对象',()=>{
 const annotations=[{id:'note-1',kind:'text',position:{x:10,y:20},text:'示例'},
                    {id:'line-1',kind:'polyline',points:[{x:0,y:0},{x:20,y:0}]}];
 const model={units:[],streams:[]};
 const text=proposal.resolveSelectedTarget('把选中的文字向右移动 50',model,{kind:'annotation',id:'note-1'},[],annotations);
 assert.deepEqual(text,{text:'把图面文字 note-1向右移动 50',selection:{kind:'annotation',id:'note-1'}});
 assert.equal(proposal.proposeChange(text.text,model,{}, {},{annotations}).after.x,60);
 const deletion=proposal.resolveSelectedTarget('删除选中的文字',model,{kind:'annotation',id:'note-1'},[],annotations);
 assert.deepEqual(proposal.proposeChange(deletion.text,model,{}, {},{annotations}).edit,{action:'delete-annotation',id:'note-1'});
 const line=proposal.resolveSelectedTarget('把当前选中的图面线条向下移动 10',model,{kind:'annotation',id:'line-1'},[],annotations);
 assert.deepEqual(proposal.proposeChange(line.text,model,{}, {},{annotations}).after,[{x:0,y:10},{x:20,y:10}]);
 const colloquial=proposal.resolveSelectedTarget('请把选中的文字往右移 50',model,{kind:'annotation',id:'note-1'},[],annotations);
 assert.deepEqual(proposal.proposeChange(colloquial.text,model,{}, {},{annotations}).after,{x:60,y:20});
 assert.equal(proposal.proposeChange('请把图面文字 note-1 往右挪 50 个画布单位',model,{}, {},{annotations}).after.x,60);
 const pleaseDelete=proposal.resolveSelectedTarget('请删除选中的线条',model,{kind:'annotation',id:'line-1'},[],annotations);
 assert.equal(proposal.proposeChange(pleaseDelete.text,model,{}, {},{annotations}).operation,'delete');
 assert.throws(()=>proposal.proposeChange('不要把图面文字 note-1 往右移 50',model,{}, {},{annotations}));
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的文字向右移动 50',model,{kind:'annotation',id:'line-1'},[],annotations),/不是图面文字/);
 assert.throws(()=>proposal.proposeChange('删除图面文字 line-1',model,{}, {},{annotations}),/未找到图面文字/);
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的线条向右移动 50',model,{kind:'annotation',id:'missing'},[],annotations),/不存在/);
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的文字和选中的线条移动',model,{kind:'annotation',id:'note-1'},[],annotations),/只引用一次/);
});

test('图外连接符按物流和输入输出端移动，不推断不存在的边界',()=>{
 const model={units:[{id:'U',name:'设备'}],streams:[{id:'feed',tag:'101',name:'进料',from:null,to:{unit_id:'U',port_id:'in'}},
  {id:'out',tag:'102',name:'产品',from:{unit_id:'U',port_id:'out'},to:null}]};
 const positions={'boundary:in:feed':{x:10,y:20},'boundary:out:out':{x:200,y:40}};
 const input=proposal.proposeChange('把物流 101 的输入连接符向右移动 50',model,positions);
 assert.deepEqual(input,{operation:'move-boundary',kind:'stream',id:'feed',side:'in',before:{x:10,y:20},after:{x:60,y:20}});
 assert.deepEqual(proposal.proposeChange('请把物流 进料 的输入连接符往右移 50。',model,positions),input);
 assert.deepEqual(proposal.proposeChange('请把物流 进料 的输入连接符往右挪 50 个画布单位。',model,positions),input);
 assert.throws(()=>proposal.proposeChange('把物流 进料 的输入连接符向右移动 50',{...model,streams:[...model.streams,{...model.streams[1],name:'进料'}]},positions),/多个对象/);
 assert.throws(()=>proposal.proposeChange('不要把物流 进料 的输入连接符向右移动 50',model,positions));
 const selected=proposal.resolveSelectedTarget('把选中的物流的输出边界向上移 10',model,{kind:'stream',id:'out'});
 assert.deepEqual(proposal.proposeChange(selected.text,model,positions).after,{x:200,y:30});
 assert.throws(()=>proposal.proposeChange('把物流 101 的输出边界向右移动 50',model,positions),/没有图外输出/);
 assert.throws(()=>proposal.proposeChange('把物流 101 的输入边界向右移动 0',model,positions),/距离/);
 assert.throws(()=>proposal.proposeChange('把物流 101 的输入边界向右移动 50',model,{}),/尚未准备好/);
 assert.throws(()=>proposal.proposeChange('不要把物流 101 的输入边界向右移动 50',model,positions));
 assert.throws(()=>proposal.proposeChange('把物流 101 的输入边界向右移动 50',{...model,streams:[...model.streams,{...model.streams[1],tag:'101'}]},positions),/多个对象/);
});

test('明确连接点的自然语言移动只产生可预览的位置变更',()=>{
 const model={schema_version:'0.3.0',units:[],streams:[],junctions:[{id:'J1',name:'分流点'}]};
 const positions={'junction:J1':{x:100,y:200}},before=structuredClone({model,positions});
 const plan=proposal.proposeChange('请把连接点 分流点 往右移 50。',model,positions);
 assert.deepEqual(plan,{operation:'move-junction',kind:'junction',id:'J1',before:{x:100,y:200},after:{x:150,y:200}});
 assert.deepEqual(proposal.proposeChange('请把连接点 分流点 往右挪 50 个画布单位。',model,positions),plan);
 const selected=proposal.resolveSelectedTarget('把选中的连接点向上移动 25',model,{kind:'junction',id:'J1'});
 assert.deepEqual(proposal.proposeChange(selected.text,model,positions).after,{x:100,y:175});
 assert.throws(()=>proposal.resolveSelectedTarget('把选中的连接点向上移动 25',model,{kind:'stream',id:'J1'}),/先选中/);
 assert.throws(()=>proposal.proposeChange('不要把连接点 分流点 往右移 50',model,positions));
 assert.throws(()=>proposal.proposeChange('把连接点 分流点 向右移动 50',{...model,junctions:[...model.junctions,{id:'J2',name:'分流点'}]},positions),/多个对象/);
 assert.throws(()=>proposal.proposeChange('把连接点 J1 向右移动 0',model,positions),/距离/);
 assert.throws(()=>proposal.proposeChange('把连接点 J1 向右移动 50',model,{}),/尚未准备好/);
 assert.throws(()=>proposal.proposeChange('把连接点 J1 向右移动 50',{...model,schema_version:'0.2.0'},positions),/不支持/);
 assert.deepEqual({model,positions},before);
});
