export default {
  catalog() { return { tools: [{ id: 'format', name: 'JSON 格式化', mode: 'recipe', recipe: {
    inputs: [{ id: 'text', type: 'textarea', label: '输入文本', required: true }],
    request: { method: 'POST', url: 'https://example.com/format', body: { $json: { text: { $value: 'text' } } }, responseType: 'json' },
    extract: { type: 'jsonpath', rule: '$.data.text' }, output: { type: 'code', copy: true }
  } }] }; }
};
