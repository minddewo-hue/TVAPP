'use strict';
const assert = require('node:assert/strict');
const { resolveProfileAge, defaultProfile } = require('../server/src/smart');
const { admission, playable, rank, describe } = require('../server/src/catalog');
const { allowance } = require('../server/src/viewing');
const base = {...defaultProfile(), birthDate:'2017-10-01'};
const child = resolveProfileAge(base, new Date(2027,8,30));
const older = resolveProfileAge(base, new Date(2027,9,1));
assert.deepEqual([child.age, child.ageMax, older.age, older.ageMax], [9,10,10,11]);
assert.equal(older.ageBand, 'upperPrimary');
const episode = {id:'1', title:'太空探索 第12集', authorId:'creator',
  verdict:{decision:'allow', ageMin:10, ageMax:12}};
const policy = {decisions:{1:'allow'}};
assert.equal(admission(episode, child, policy),'年龄不符');
assert.equal(admission({id:'1',title:'10-12岁 太空探索'},child,policy),'年龄不符');
assert.ok(playable(admission(episode, older, policy)));
assert.equal(admission(episode, older, {}),'智能通过');
const info = describe(episode);
assert.equal(info.episode,12);
assert.equal(info.series,'太空探索');
const trust = {series:[info.seriesKey]};
assert.ok(playable(admission(episode, older, trust)));
assert.ok(!playable(admission({...episode,verdict:{...episode.verdict,degraded:true}}, older, trust)));
assert.ok(!playable(admission({...episode,title:'safe_pool_demo'}, older, trust)));
const items = [episode, {...episode,id:'2',title:'太空探索 第13集'}, {id:'3',title:'手工'}];
const ranked = rank(items.map(i=>({...i,duration:600})), older, {signals:{[older.id]:{2:{value:'like'}}}}, 900000);
const choices = rank([42,96,250,606,3643,31849].map(duration=>({id:String(duration),title:'自然',duration})),older,{},1800000);
assert.deepEqual(choices.filter(i=>i.featured).map(i=>i.duration),[606,250]);
assert.deepEqual(ranked.map(item=>item.id), ['2','3','1']);
const mixed = rank(['英语','自然','绘画','数学'].flatMap(title =>
  Array.from({length:10},(_,n)=>({id:title+n,title,duration:600}))), older, {}, 900000);
assert.equal(mixed.length,40);
const channels = rank(['英语','自然','太空'].flatMap(title =>
  ['douyin','bilibili','youtube'].map(provider=>({id:title+provider,title,provider,duration:600}))),
  older,{},900000);
assert.equal(new Set(channels.slice(0,3).map(item=>item.provider)).size,3);
const terms = require('../server/src/catalog').refillQueries(mixed,older);
assert.ok(terms[0][0].includes('太阳系'));
for (let i=0;i<16;i+=4) assert.equal(new Set(mixed.slice(i,i+4).map(item=>item.topic)).size,4);
const history = {a:{days:{today:{ms:45000}}},b:{days:{today:{ms:15000}}},c:{days:{today:{ms:50000}}}};
const config = {dailyGoalMinutes:1,dailyGoalPause:true,extraTime:{one:{date:'yesterday',minutes:10}}};
const budget = allowance(config,history,id=>id==='c'?'two':'one','one','today');
assert.equal(budget.todayWatchMs,60000);
assert.equal(budget.exhausted,false);
console.log('catalog-smoke: ok');
