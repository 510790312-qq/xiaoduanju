const FEED_ID = 'ifanr';
const FEED_URL = 'https://www.ifanr.com/feed';
let cachedFeed = null;

async function loadFeed() {
  if (cachedFeed) return cachedFeed;
  if (!host.has('rss')) throw host.error('E_UNSUPPORTED', '当前宿主不支持原生 RSS 解析');
  const response = await host.http.get(FEED_URL);
  if (response.status !== 200) throw host.error('E_HTTP', '爱范儿 Feed 请求失败：' + response.status);
  const feed = host.rss.parse(response.body, FEED_URL);
  feed.articles = feed.articles.map(article => Object.assign({}, article, { feedId: FEED_ID }));
  cachedFeed = feed;
  return feed;
}

function filtered(rows, arg) {
  const query = String(arg.query || '').trim().toLowerCase();
  return rows.filter(row => {
    if (arg.feedId && row.feedId !== arg.feedId) return false;
    if (arg.filter === 'unread' && row.read === true) return false;
    if (arg.filter === 'starred' && row.starred !== true) return false;
    if (arg.filter === 'readLater' && row.readLater !== true) return false;
    const tags = Array.isArray(row.tags) ? row.tags.join(' ') : '';
    return !query || (row.title + ' ' + (row.summary || '') + ' ' + (row.author || '') + ' ' + tags)
      .toLowerCase().includes(query);
  });
}

function pageOf(rows, arg) {
  const page = Math.max(1, Number(arg.page) || 1);
  const pageSize = 5;
  const start = (page - 1) * pageSize;
  const hasMore = start + pageSize < rows.length;
  return {
    items: rows.slice(start, start + pageSize),
    hasMore,
    nextCursor: hasMore ? String(page + 1) : null
  };
}

export default {
  async feeds() {
    const feed = await loadFeed();
    return {
      groups: [{ id: 'technology', name: '科技资讯' }],
      feeds: [{
        id: FEED_ID,
        name: feed.title || '爱范儿',
        url: FEED_URL,
        groupId: 'technology',
        icon: feed.icon || 'https://www.ifanr.com/favicon.ico',
        description: '爱范儿全文 RSS：产品、科技与生活方式'
      }]
    };
  },
  async articles(arg) {
    const feed = await loadFeed();
    return pageOf(filtered(feed.articles, arg), arg);
  },
  async article({ feedId, id }) {
    const feed = await loadFeed();
    const article = feed.articles.find(row => row.feedId === feedId && row.id === id);
    if (!article) throw host.error('E_NOT_FOUND', '文章不存在或已更新');
    return article;
  },
  async search(arg) {
    const feed = await loadFeed();
    return pageOf(filtered(feed.articles, arg), arg);
  }
};
