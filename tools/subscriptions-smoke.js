'use strict';
const assert = require('node:assert/strict');
const {Subscriptions} = require('../server/src/subscriptions');
const {describe} = require('../server/src/catalog');
const item = {author:'同名',authorId:'1',title:'科学 第1集',provider:'bilibili'};
const key=describe(item).seriesKey;
assert.ok(key);
assert.notEqual(key,describe({...item,provider:'youtube'}).seriesKey);
assert.notEqual(key,describe({...item,authorId:'2'}).seriesKey);
assert.equal(describe({...item,authorId:''}).seriesKey,'');
const records=[{uid:'1'}];
const seen=new Set(), calls=[];
let interrupted=true;
const source={async biliPosts(uid,page){
  calls.push(page);
  if(page===2 && interrupted) throw Error('offline');
  return {entries:[{...item,id:'BV123456789'+page,duration:600}],more:page<3};
}};
const jobs=new Subscriptions(records,source,async items=>{
  for(const entry of items) {
    assert.equal(entry.authorId,'1');
    seen.add(entry.id);
  }
},async()=>{});
(async()=>{
  const record=records[0];
  await Promise.all([jobs.sync(record),jobs.sync(record)]);
  assert.equal(record.page,2);
  assert.equal(record.error,'offline');
  interrupted=false;
  await jobs.sync(record);
  await jobs.sync(record);
  record.paused=true;
  await jobs.sync(record);
  assert.deepEqual(calls,[1,2,2,3,1,2,3]);
  assert.equal(seen.size,3);
  assert.equal(record.error,'');
  console.log('subscriptions-smoke: ok');
})();
