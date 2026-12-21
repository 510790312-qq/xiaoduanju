export default {
  catalog() { return { tools: [{ id: 'read', name: '读取所选文本', mode: 'native' }] }; },
  view({ values, result }) { return { title: '文件读取', body: [
    { type: 'textField', id: 'handle', label: '授权句柄', value: values.handle || '' },
    { type: 'button', id: 'read', title: '读取', action: 'read' },
    { type: 'code', text: result ? result.text : '' }
  ] }; },
  async action({ values }) {
    const text = await host.file.readText({ handle: String(values.handle || '') });
    return { result: { text } };
  }
};
