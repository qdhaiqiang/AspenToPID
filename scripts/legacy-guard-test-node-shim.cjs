// Event tests do not render a graph. Fail if the X6 constructor is ever invoked.
const Module = require('module');
const load = Module._load;
Module._load = function (request, ...args) {
  if (request === '@antv/x6') return {Graph: class { constructor() { throw new Error('Event guard test must not construct X6'); } }};
  return load.call(this, request, ...args);
};
