'use strict';

const crypto = require('node:crypto');

function remoteItem(entry, keyword) {
  const {provider, id, title, author, description, duration, cover} = entry;
  if (!title || duration < 90 || duration > 5400 || !Number.isFinite(duration)) return null;
  const page = Math.max(0, Math.round(Number(entry.page) || 0));
  const episode = Math.max(0, Math.round(Number(entry.episode) || 0));
  let url;
  if (provider === 'bilibili' && /^BV[a-zA-Z0-9]{10}$/.test(id)) {
    url = page > 1
      ? `https://www.bilibili.com/video/${id}?p=${page}`
      : `https://www.bilibili.com/video/${id}`;
  } else if (provider === 'youtube' && /^[\w-]{11}$/.test(id)) {
    url = `https://www.youtube.com/watch?v=${id}`;
  } else return null;
  return {
    id: 'link-' + crypto.createHash('sha1').update(url).digest('hex').slice(0,16),
    mediaKind:'remote', provider, url, title, author, description, duration, cover, keyword,
    authorId:String(entry.authorId || ''), collectionId:String(entry.collectionId || ''),
    collectionTitle:entry.collectionTitle || '',
    ...(page > 0 ? { page } : {}),
    ...(episode > 0 ? { episode } : {})
  };
}

function createDiscovery(search, providers) {
  const cooldown = new Map();
  return async keyword => {
    const available = providers.filter(p=>(cooldown.get(p)||0)<=Date.now());
    const groups = await Promise.all(available.map(async provider=>{
      try {
        const found = await search(provider, keyword);
        return provider === 'douyin' ? found :
          found.map(entry=>remoteItem({...entry,provider},keyword)).filter(Boolean);
      } catch {
        cooldown.set(provider,Date.now()+15*60000);
        console.warn(`Search unavailable: ${provider}`);
        return [];
      }
    }));
    const result = [];
    for (let i=0;i<Math.max(0,...groups.map(g=>g.length));i++) {
      for (const group of groups) if (group[i]) result.push(group[i]);
    }
    return result;
  };
}

module.exports = {createDiscovery,remoteItem};
