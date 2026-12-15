// Capture after X6 has laid out the routes and finished its deferred label placement.
async function loadPages(request, capture, signal) {
  let previous;
  let message;
  const deadline = Date.now() + 12000;
  while (Date.now() < deadline) {
    await new Promise(resolve => setTimeout(resolve, 300));
    signal.throwIfAborted();
    let rendered;
    try {
      rendered = capture();
    } catch (error) {
      previous = undefined;
      message = error.message;
      continue;
    }
    const signature = JSON.stringify(rendered);
    if (previous !== signature) {
      previous = signature;
      continue;
    }
    const response = await fetch('/api/plot/preview', {
      method: 'POST', headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({...request, rendered}), signal
    });
    const result = await response.json();
    if (!response.ok) throw Error(result.error?.message || 'A1 图册生成失败。');
    if (!Array.isArray(result.pages) || !result.pages.length ||
        result.pages.some(page => !page.code || !page.title || !page.svg))
      throw Error('本次排版没有返回完整图页，请重新生成。');
    return result.pages;
  }
  throw Error(message || '请等待画布完成排版后重试。');
}

module.exports = {loadPages};
