export default {
  catalog() {
    return {
      categories: [{ id: 'query', name: '信息查询' }],
      tools: [{
        id: 'lookup',
        name: '隐私信息查询',
        description: '输入 IP、域名或接口支持的查询内容，以原生字段卡片查看结果',
        category: 'query',
        tags: ['IP', '域名', '查询'],
        keywords: ['privacy', 'lookup', 'ip'],
        featured: true,
        mode: 'recipe',
        recipe: {
          inputs: [{
            id: 'value', type: 'textField', label: '查询内容', required: true,
            placeholder: '例如 8.8.8.8', action: 'execute'
          }],
          request: {
            method: 'GET',
            url: 'https://privacy.aiuys.com/api/query?value={value}',
            headers: { Accept: 'application/json' },
            responseType: 'json',
            timeoutMs: 30000,
            retries: 0,
            followRedirects: true
          },
          extract: { type: 'jsonpath', rule: '$' },
          output: {
            type: 'components',
            components: [
              { component: 'badge', path: '$.code', equals: 0, text: '查询成功' },
              { component: 'heading', text: '查询结果' },
              { component: 'card', id: 'names', path: '$.data.names', title: '姓名', data: true },
              { component: 'card', id: 'nicknames', path: '$.data.nicknames', title: '昵称', data: true },
              { component: 'card', id: 'phones', path: '$.data.phone_numbers', title: '手机号码', data: true },
              { component: 'card', id: 'ids', path: '$.data.id_numbers', title: '证件号码', data: true },
              { component: 'card', id: 'qq', path: '$.data.qq_numbers', title: 'QQ 号码', data: true },
              { component: 'card', id: 'weibo', path: '$.data.wb_numbers', title: '微博账号', data: true },
              { component: 'card', id: 'passwords', path: '$.data.passwords', title: '密码', data: true },
              { component: 'card', id: 'emails', path: '$.data.emails', title: '邮箱', data: true },
              { component: 'card', id: 'addresses', path: '$.data.addresses', title: '地址', data: true }
            ],
            empty: {
              component: 'empty',
              title: '没有查询到相关信息',
              text: '接口未返回可展示的姓名、账号、邮箱或地址等内容'
            }
          }
        }
      }]
    };
  }
};
