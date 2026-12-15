const prefix = 'aspen-session-chat/';
const pending = new Map();
const inFlight = new Map();
let sequence = 0;

async function request(url, options) {
  const response = await fetch(url, {cache: 'no-store', ...options});
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(data.error?.message || `读取会话失败（HTTP ${response.status}）`);
  return data;
}

function upload(session, draft) {
  const form = new FormData();
  form.append('id', draft.id);
  form.append('text', draft.text || '');
  form.append('images', String(draft.images.length));
  draft.images.forEach(({file, purpose}, index) => {
    form.append('image' + index, file);
    form.append('use' + index, purpose || '');
  });
  if (draft.source) form.append('source', draft.source);
  if (draft.file) form.append('simulation', draft.file);
  const url = session ? '/api/sessions/' + encodeURIComponent(session) + '/materials' : '/api/sessions';
  return request(url, {method: 'POST', body: form});
}

function enqueue(session, messages) {
  for (const message of messages) {
    const key = prefix + session + '/' + message.id;
    const record = {order: Date.now() * 1000 + (sequence++ % 1000), message};
    pending.set(key, record);
    try { localStorage.setItem(key, JSON.stringify(record)); } catch { /* In-memory entries still flush to the server. */ }
  }
}

function entries(session) {
  const start = prefix + session + '/';
  const records = new Map();
  try {
    for (let i = 0; i < localStorage.length; i++) {
      const key = localStorage.key(i);
      if (key?.startsWith(start)) records.set(key, JSON.parse(localStorage.getItem(key)));
    }
  } catch { /* Local storage is optional. */ }
  for (const [key, record] of pending) if (key.startsWith(start)) records.set(key, record);
  return [...records].sort((a, b) => a[1].order - b[1].order);
}

function flush(session) {
  if (inFlight.has(session)) return inFlight.get(session);
  const promise = (async () => {
    for (;;) {
      const batch = entries(session).slice(0, 100);
      if (!batch.length) return;
      await request('/api/sessions/' + encodeURIComponent(session) + '/chat', {
        method: 'POST', headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({messages: batch.map(([, record]) => record.message)})
      });
      for (const [key] of batch) {
        pending.delete(key);
        try { localStorage.removeItem(key); } catch { /* No persistent copy. */ }
      }
    }
  })().finally(() => inFlight.delete(session));
  inFlight.set(session, promise);
  return promise;
}

function activeId(id) {
  const hash = window.location.hash;
  if (id === undefined) {
    if (hash === '#new') return null;
    const match = /^#session\/([A-Za-z0-9-]{1,80})$/.exec(hash);
    if (match) return match[1];
  } else {
    const url = new URL(window.location.href);
    url.hash = id ? 'session/' + id : 'new';
    window.history.replaceState(window.history.state, '', url);
  }
  try {
    if (id === undefined) return sessionStorage.getItem('aspen-active-session') || localStorage.getItem('aspen-active-session');
    for (const storage of [sessionStorage, localStorage]) {
      if (id) storage.setItem('aspen-active-session', id);
      else storage.removeItem('aspen-active-session');
    }
  } catch { /* The session list also works without browser storage. */ }
}

async function sourceFile(session, file) {
  const response = await fetch('/api/sessions/' + encodeURIComponent(session) + '/files/' + file.id);
  if (!response.ok) throw new Error('无法读取这条消息中的模拟数据。');
  return new File([await response.blob()], file.name, {type: 'application/json'});
}

module.exports = {request, upload, enqueue, flush, activeId, sourceFile};
