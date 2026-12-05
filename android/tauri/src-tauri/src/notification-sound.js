(() => {
  const channel = window.lumiverseNotificationSound;
  if (window !== window.top || !channel || window.__LUMIVERSE_ANDROID_AUDIO__) return;
  const pending = new Map();
  let sequence = 0;
  channel.onmessage = event => {
    const reply = JSON.parse(event.data);
    const request = pending.get(reply.id);
    if (!request) return;
    pending.delete(reply.id);
    clearTimeout(request.timer);
    request.resolve(reply.played === true);
  };
  const post = (action, data) => new Promise((resolve, reject) => {
    const id = String(++sequence);
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error('Native notification sound request timed out.'));
    }, 5000);
    pending.set(id, { resolve, timer });
    try { channel.postMessage(JSON.stringify({ id, action, data })); }
    catch (error) { clearTimeout(timer); pending.delete(id); reject(error); }
  });
  Object.defineProperty(window, '__LUMIVERSE_ANDROID_AUDIO__', { value: Object.freeze({
    play: data => post('play', data),
    stop: () => post('stop'),
  }) });
  window.addEventListener('pagehide', () => { void post('stop').catch(() => {}); });
})();
