async function loadArticles() {
  const response = await host.http.get('https://example.com/rss/articles.json');
  if (response.status !== 200) throw host.error('E_HTTP', '夹具请求失败：' + response.status);
  return JSON.parse(response.body).items;
}

function filterRows(rows, arg) {
  const query = String(arg.query || '').trim().toLowerCase();
  return rows.filter(row => {
    if (arg.feedId && row.feedId !== arg.feedId) return false;
    if (arg.filter === 'unread' && row.unread === false) return false;
    if (arg.filter === 'starred' && row.starred !== true) return false;
    if (arg.filter === 'readLater' && row.readLater !== true) return false;
    return !query || (row.title + ' ' + (row.summary || '') + ' ' + (row.author || '')).toLowerCase().includes(query);
  });
}

function pageOf(rows, arg) {
  const page = Math.max(1, Number(arg.page) || 1);
  const pageSize = 2;
  const start = (page - 1) * pageSize;
  const items = rows.slice(start, start + pageSize);
  return { items, hasMore: start + pageSize < rows.length, nextCursor: String(page + 1) };
}

export default {
  feeds() {
    return {
      groups: [{ id: 'examples', name: '示例分组' }],
      feeds: [{ id: 'demo', name: '演示频道', url: 'https://example.com/feed', groupId: 'examples', description: '本地契约夹具' }]
    };
  },
  async articles(arg) { return pageOf(filterRows(await loadArticles(), arg), arg); },
  async article({ feedId, id }) {
    const article = (await loadArticles()).find(row => row.feedId === feedId && row.id === id);
    if (!article) throw host.error('E_NOT_FOUND', '文章不存在');
    return article;
  },
  async search(arg) { return pageOf(filterRows(await loadArticles(), arg), arg); }
};
