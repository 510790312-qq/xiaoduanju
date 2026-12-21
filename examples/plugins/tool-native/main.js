export default {
  catalog() { return { tools: [{ id: 'steps', name: '两步任务', mode: 'native' }] }; },
  view({ state, result }) { return { title: '两步任务', body: [
    { type: 'progress', value: (state.count || 0) / 2 },
    { type: 'button', id: 'next', title: '执行下一步', action: 'next' },
    { type: 'text', text: result ? result.text : '尚未开始' }
  ] }; },
  action({ state }) {
    const count = Number(state.count || 0) + 1;
    return { state: { count }, result: { text: count >= 2 ? '任务完成' : '已完成第一步' }, next: count === 1 ? { action: 'next', afterMs: 1 } : null };
  }
};
