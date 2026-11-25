/* Legacy edit paths must not silently downgrade future or branch-aware models. */
function supportsLegacyModel(model) {
  const endpoint = value => value === null || (!!value && typeof value === 'object' && !Array.isArray(value) &&
    Object.keys(value).length === 2 && typeof value.unit_id === 'string' && typeof value.port_id === 'string');
  return !!model && ['0.1.0', '0.2.0'].includes(model.schema_version) && !Object.hasOwn(model, 'junctions') &&
    Array.isArray(model.streams) && model.streams.every(stream => stream && Object.hasOwn(stream, 'from') &&
      Object.hasOwn(stream, 'to') && endpoint(stream.from) && endpoint(stream.to));
}
function requireLegacyModel(model) {
  if (!supportsLegacyModel(model))
    throw new Error('当前编辑路径不支持此工艺模型版本或连接点；未修改模型');
}
module.exports = {requireLegacyModel, supportsLegacyModel};
