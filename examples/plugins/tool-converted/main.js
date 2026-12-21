export default {
  catalog() { return { tools: [{ id: 'get-pet', name: '转换后的接口', mode: 'recipe', recipe: {
    inputs: [{ id: 'petId', type: 'textField', required: true }],
    request: { url: 'https://example.com/pets/{petId}', responseType: 'json' },
    extract: { type: 'jsonpath', rule: '$.data.text' }, output: { type: 'json' }
  } }] }; }
};
