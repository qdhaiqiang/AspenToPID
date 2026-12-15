/* Per-sheet bindings take precedence over the equipment-type default.
 * A missing referenced symbol stays missing; never substitute a different one. */
function bindingFor(model, unitId) {
  return model?.drawing_rules?.unit_symbols?.[unitId] || null;
}
function symbolIdFor(model, unit, mapping) {
  const binding = bindingFor(model, unit.id);
  return binding ? binding.symbol_id : mapping?.[unit.type];
}
function symbolFor(model, unit, symbols, mapping) {
  const id = symbolIdFor(model, unit, mapping);
  return (symbols || []).find(symbol => symbol.id === id && symbol.kind === unit.type) || null;
}
module.exports = {bindingFor, symbolIdFor, symbolFor};
