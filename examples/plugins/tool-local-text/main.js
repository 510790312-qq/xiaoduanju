export default {
  catalog() { return { tools: [{ id: 'uppercase', name: '文本转大写', mode: 'native' }] }; },
  view({ values, result }) {
    return { title: '文本转大写', body: [
      { type: 'textarea', id: 'text', label: '输入文本', value: values.text || '' },
      { type: 'button', id: 'run', title: '开始', action: 'run' },
      result ? { type: 'code', id: 'output', text: result.text, copy: true } : { type: 'empty', title: '等待处理' }
    ] };
  },
  action({ values }) { return { result: { text: String(values.text || '').toUpperCase() } }; }
};
