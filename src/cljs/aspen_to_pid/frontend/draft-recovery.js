// Local recovery is per browser origin. A compare-and-swap revision prevents tabs from silently overwriting one another.
const DB_NAME = 'aspen-to-pid-draft-recovery';
const STORE = 'drafts';
function open(indexedDB = globalThis.indexedDB) {
  return new Promise((resolve, reject) => {
    if (!indexedDB) return reject(new Error('此浏览器无法使用本地草稿恢复。'));
    const request = indexedDB.open(DB_NAME, 1);
    request.onupgradeneeded = () => request.result.createObjectStore(STORE, {keyPath:'id'});
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(new Error('无法打开本地草稿存储。'));
    request.onblocked = () => reject(new Error('本地草稿存储被其他页面阻塞。'));
  });
}
async function readAll(indexedDB) {
  const db = await open(indexedDB);
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE, 'readonly'), req = tx.objectStore(STORE).getAll();
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(new Error('读取本地草稿失败。'));
    tx.oncomplete = () => db.close();
    tx.onabort = () => { db.close(); reject(new Error('读取本地草稿失败。')); };
  });
}
async function change(id, expectedRevision, owner, action, payload, indexedDB) {
  const db = await open(indexedDB);
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE, 'readwrite'), store = tx.objectStore(STORE), req = store.get(id);
    let result, error;
    req.onsuccess = () => {
      const row = req.result;
      const conflict = action === 'claim'
        ? !row || row.revision !== expectedRevision
        : (row ? row.revision !== expectedRevision || row.owner !== owner : expectedRevision !== 0);
      if (conflict) { error = new Error('本地草稿已被其他页面修改，请重新选择恢复。'); tx.abort(); return; }
      if (action === 'delete') { store.delete(id); result = null; return; }
      if (action === 'claim') result = {...row, owner, revision:row.revision + 1};
      else result = {id, owner, revision:expectedRevision + 1, updatedAt:Date.now(), payload};
      store.put(result);
    };
    req.onerror = () => { error = new Error('本地草稿读取失败。'); tx.abort(); };
    tx.oncomplete = () => { db.close(); resolve(result); };
    tx.onabort = () => { db.close(); reject(error || new Error('本地草稿保存失败，可能是存储空间不足。')); };
    tx.onerror = () => {};
  });
}
module.exports = {readAll, change};

// Each tab serializes its own writes. A claimed draft invalidates writers in other tabs.
function createSession(owner, onError = () => {}, onSaved = () => {}) {
  const states = new Map();
  const stateFor = id => {
    if (!states.has(id)) states.set(id, {revision:0, chain:Promise.resolve(), closed:false, failed:false});
    return states.get(id);
  };
  function save(id, payload, sequence) {
    const state = stateFor(id);
    if (state.closed || state.failed) return;
    state.chain = state.chain.then(async () => {
      if (state.closed || state.failed) return;
      const row = await change(id, state.revision, owner, 'save', payload);
      state.revision = row.revision;
      onSaved(id, row.revision, sequence);
    }).catch(error => { state.failed = true; onError(error); });
  }
  async function claim(row) {
    const existing = states.get(row.id);
    if (existing) {
      await existing.chain;
      if (!existing.failed) {
        const current = (await readAll()).find(item => item.id === row.id);
        if (!current || current.owner !== owner || current.revision !== existing.revision) {
          throw new Error('本地草稿已被其他页面修改，请重新选择恢复。');
        }
        return current;
      }
      states.delete(row.id);
    }
    const claimed = await change(row.id, row.revision, owner, 'claim');
    states.set(row.id, {revision:claimed.revision, chain:Promise.resolve(), closed:false, failed:false});
    return claimed;
  }
  async function remove(id) {
    const state = states.get(id);
    if (!state) return;
    state.closed = true;
    await state.chain;
    if (state.failed) throw new Error('本地草稿状态已变化，未自动删除；请检查草稿列表。');
    if (state.revision) await change(id, state.revision, owner, 'delete');
    states.delete(id);
  }
  function retry(id) {
    const state = states.get(id);
    if (state && !state.closed) state.failed = false;
  }
  return {save, claim, remove, retry, readAll};
}
module.exports.createSession = createSession;

async function verifyPayload(payload, expectedId) {
  const source = payload?.source, bytes = payload?.bytes, snapshot = payload?.snapshot;
  if (!snapshot?.case) throw new Error('本地草稿缺少有效的模型或源文件。');
  if (payload.base && (typeof payload.base.id !== 'string' || !/^[a-zA-Z0-9-]{1,80}$/.test(payload.base.id) ||
      !Number.isSafeInteger(payload.base.version) || payload.base.version < 1 || !payload.base.snapshot?.case)) {
    throw new Error('本地草稿的服务器版本绑定无效。');
  }
  if (source || bytes) {
    if (!source || !(bytes instanceof ArrayBuffer) || bytes.byteLength !== source.size_bytes || bytes.byteLength > 2 * 1024 * 1024) {
      throw new Error('本地草稿缺少有效的模型或源文件。');
    }
    const hash = [...new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))].map(x => x.toString(16).padStart(2, '0')).join('');
    if (hash !== source.sha256) throw new Error('本地草稿源文件摘要不一致。');
    const pages = snapshot.drawing_book?.sheets || [{snapshot}];
    if (!pages.some(page => ['sha256','format','size_bytes'].every(key => page.snapshot?.input_source?.[key] === source[key]))) {
      throw new Error('本地草稿中没有与源文件匹配的图页。');
    }
  }
  return payload;
}
module.exports.verifyPayload = verifyPayload;
