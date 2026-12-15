import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import candidate from '../src/cljs/aspen_to_pid/frontend/continuous-candidate.js';
import pumpStation from '../src/cljs/aspen_to_pid/frontend/pump-station.js';

const model=JSON.parse(await readFile(new URL('../fixtures/synthetic/methanol-water-30-99-simulation.json',import.meta.url)));
const pid=candidate.candidateDefaults(model).pid;
test('three independently identified pump trains use their own process connections and return destinations',()=>{
  const scenes=pid.pump_stations.map(station=>pumpStation.schematic(model,station));
  const allTags=scenes.flatMap(s=>s.devices.map(d=>d.tag));
  assert.equal(allTags.length,54);
  assert.equal(new Set(allTags).size,54);
  assert.ok(scenes[2].labels.some(label=>label.text.includes('最小流量返回 T-101 塔釜')));
  assert.ok(scenes[1].labels.some(label=>label.text.includes('最小流量返回 V-101')));
  for(const scene of scenes) {
    for(const device of scene.devices)
      assert.ok(scene.paths.some(p=>p.id.startsWith(device.pipe+':')));
    assert.equal(scene.devices.filter(d=>d.kind==='thermal').length,2);
    const manifold=scene.paths.find(p=>p.id==='discharge-join');
    assert.equal(manifold.bulges.filter(Boolean).length,3);
    assert.equal(manifold.svg.match(/ A /g).length,3);
  }
  assert.throws(()=>pumpStation.schematic(model,{...pid.pump_stations[0],inlet:pid.pump_stations[1].inlet}),/进出口/);
});
test('reviewing a pump option changes both the physical circuit and its equipment',()=>{
  const station=structuredClone(pid.pump_stations[0]);
  Object.assign(station,{standby:false,minimum_flow:false,thermal_relief:false,filter:false});
  station.tags['A-check']='NRV-CHANGED';
  const result=pumpStation.schematic(model,station);
  assert.ok(!result.devices.some(d=>d.train==='B'||['thermal','filter','restriction'].includes(d.kind)));
  assert.ok(!result.paths.some(p=>p.id.includes('minimum-return')||p.id.includes('thermal-return')));
  assert.equal(result.devices.find(d=>d.id==='A-check').tag,'NRV-CHANGED');
});
