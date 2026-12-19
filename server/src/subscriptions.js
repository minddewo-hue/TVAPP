'use strict';
const {remoteItem} = require('./discovery');

class Subscriptions {
  constructor(records,source,ingest,save) {
    Object.assign(this,{records,source,ingest,save});
    this.jobs = new Map();
  }

  sync(record) {
    if (record.paused) return;
    if (!this.jobs.has(record.uid)) {
      this.jobs.set(record.uid,this.run(record).finally(()=>this.jobs.delete(record.uid)));
    }
    return this.jobs.get(record.uid);
  }

  async run(record) {
    const active = ()=>this.records.includes(record) && !record.paused;
    try {
      while (active()) {
        const page = record.page || 1;
        let batch;
        try {
          batch = await this.source.biliPosts(record.uid,page);
        } catch (error) {
          if (page!==1) throw error;
          const found = await this.source.searchBilibili(record.name);
          const entries = found.filter(e=>e.authorId===record.uid);
          if (!entries.length) throw error;
          batch = {entries,partial:error.message};
        }
        if (!active()) return;
        const items = batch.entries.filter(e=>e.authorId===record.uid)
          .map(e=>remoteItem(e,'')).filter(Boolean);
        await this.ingest(items,record.deviceId);
        if (!active()) return;
        record.page = batch.more && page<3 ? page+1 : 1;
        record.scope = batch.partial ? `仅搜索命中 ${items.length} 条，投稿接口受限 (${batch.partial})`
          : '最近 90 条投稿内，时长 2 至 60 分钟';
        if (record.page===1) {
          record.lastSuccess = Date.now();
          record.next = Date.now()+6*3600000;
          record.error = '';
        }
        await this.save();
        if (record.page===1) return;
      }
    } catch (error) {
      record.error = error.message.slice(0,160);
      record.next = Date.now()+3600000;
      await this.save();
    }
  }
}
module.exports = {Subscriptions};
