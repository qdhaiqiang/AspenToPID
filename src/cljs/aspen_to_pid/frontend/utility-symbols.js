/* Customer-maintained equipment graphics used by utility-line fittings. */
const expandedSymbols = require('./customer-symbols-v2.js').symbols;
function vectorFitting(item) {
  return item?.symbol?.file===1 && item?.symbol?.name==='蒸汽疏水阀'
    ? expandedSymbols.find(s=>s.file===1 && s.name==='蒸汽疏水阀')?.geometry : null;
}
function vectorTransform(vertical) {
  return `${vertical?'rotate(90 48 50) ':''}translate(20.75675676 36) scale(0.3783783784)`;
}
module.exports={vectorFitting,vectorTransform};
