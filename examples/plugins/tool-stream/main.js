export default {
  catalog() { return { tools: [{ id: 'sse', name: '流式文本', mode: 'native' }] }; },
  view({ result }) { return { title: '流式文本', body: [
    { type: 'button', id: 'start', title: '开始接收', action: 'start' },
    { type: 'code', text: result ? result.text : '' }
  ] }; },
  async action() {
    const streamId = await host.stream.openHttp({ url: 'https://example.com/events', responseType: 'stream' });
    const first = await host.stream.next({ streamId, timeoutMs: 1000 });
    const second = await host.stream.next({ streamId, timeoutMs: 1000 });
    await host.stream.close({ streamId });
    return { result: { text: first.text + second.text } };
  }
};
