/* 对显式端口语义做一致性初筛，不推断真实接管或适用工艺方案。 */
const pack = require('./distillation-rules-v1.js');

function check(model) {
  const findings = [];
  for (const unit of model?.units || []) {
    for (const rule of pack.rules) {
      if (unit.process_role !== rule.unit_role) continue;
      for (const port of unit.ports || []) {
        if (port.process_role !== rule.port_role) continue;
        const entity = `${unit.id}/${port.id}`;
        if (port.direction !== rule.direction)
          findings.push({severity:'blocker',code:`${rule.id}_DIRECTION`,entity,message:rule.recommendation});
        if (rule.allowed_phases && port.phase && port.phase !== 'unknown' && !rule.allowed_phases.includes(port.phase))
          findings.push({severity:'blocker',code:`${rule.id}_PHASE`,entity,message:rule.recommendation});
      }
    }
  }
  return findings;
}
module.exports = {check, revision:`${pack.id}/${pack.version}`};
