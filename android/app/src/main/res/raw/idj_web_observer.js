(function () {
  if (window.__idjObserverInstalled) return;
  window.__idjObserverInstalled = true;
  function send(value) {
    try { if (window.IDJObserver) IDJObserver.postMessage(JSON.stringify(value)); } catch (_) {}
  }
  const originalFetch = window.fetch;
  if (originalFetch) window.fetch = async function (input, init) {
    const url = typeof input === 'string' ? input : input.url;
    const method = String((init && init.method) || (input && input.method) || 'GET');
    const response = await originalFetch.apply(this, arguments);
    const event = { type: 'network', url: String(url), method, status: response.status };
    send(event);
    return response;
  };
  const open = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (method, url) {
    this.__idjRequest = { method: String(method), url: String(url) };
    this.addEventListener('loadend', function () {
      send({ type: 'network', url: this.__idjRequest.url, method: this.__idjRequest.method, status: this.status });
    });
    return open.apply(this, arguments);
  };
})();
