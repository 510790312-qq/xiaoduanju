export default {
  catalog() { return { tools: [{ id: 'links', name: '网页链接提取', mode: 'recipe', recipe: {
    inputs: [], request: { url: 'https://example.com/list', responseType: 'text' },
    extract: { type: 'css', rule: 'li a', attr: 'abs:href', each: true }, output: { type: 'cards' }
  } }] }; }
};
