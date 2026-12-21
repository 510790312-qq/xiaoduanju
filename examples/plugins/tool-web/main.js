export default {
  catalog() { return { tools: [{ id: 'web-form', name: '网页表单', mode: 'web', homepage: 'https://allowed.example/tool' }] }; },
  async action() {
    await host.web.open('https://allowed.example/tool');
    await host.web.waitFor('#q', 10000);
    await host.web.fill('#q', 'hello');
    await host.web.click('#go');
    return { result: { text: await host.web.query('#out') } };
  }
};
