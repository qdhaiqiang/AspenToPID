/* A client-side action trail; identity and time are user supplied/unverified. */
function changes(before, after, maxItems = 300, maxValue = 4000) {
  const out = [];
  const has = (o, k) => Object.prototype.hasOwnProperty.call(o, k);
  const walk = (a, b, path, ap, bp) => {
    if (ap && bp && JSON.stringify(a) === JSON.stringify(b)) return;
    if (ap && bp && a && b && typeof a === 'object' && typeof b === 'object' && Array.isArray(a) === Array.isArray(b)) {
      if (Array.isArray(a)) {
        for (let i=0;i<Math.max(a.length,b.length);i++) walk(a[i],b[i],path.concat(i),i<a.length,i<b.length);
      } else {
        for (const key of [...new Set([...Object.keys(a),...Object.keys(b)])].sort()) walk(a[key],b[key],path.concat(key),has(a,key),has(b,key));
      }
      return;
    }
    const beforeJson = ap ? JSON.stringify(a) : null;
    const afterJson = bp ? JSON.stringify(b) : null;
    // A newly copied customer vector can exceed the per-value journal limit.
    // Record its individual fields/elements without omitting any geometry.
    const added = !ap && bp && b && typeof b === 'object' && afterJson.length > maxValue;
    const removed = ap && !bp && a && typeof a === 'object' && beforeJson.length > maxValue;
    if (added || removed) {
      const object = added ? b : a;
      const keys = Array.isArray(object) ? object.map((_, i) => i) : Object.keys(object).sort();
      for (const key of keys) walk(removed ? object[key] : undefined, added ? object[key] : undefined,
        path.concat(key), removed, added);
      return;
    }
    if ((beforeJson?.length || 0)>maxValue || (afterJson?.length || 0)>maxValue || out.length>=maxItems)
      throw new Error('本次修改过大，无法完整记录；请拆分后操作。');
    out.push({path,before_present:ap,before_json:beforeJson,after_present:bp,after_json:afterJson});
  };
  walk(before,after,[],true,true);
  return out;
}
module.exports = {changes};
