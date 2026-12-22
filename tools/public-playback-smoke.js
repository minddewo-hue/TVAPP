'use strict';
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const sleep = require('node:timers/promises').setTimeout;
const {createDiscovery} = require('../server/src/discovery');
const {SmartService, normalizeConfig} = require('../server/src/smart');

async function sourcesAndCache(dir) {
  let attempts=0;
  const search=createDiscovery(async provider=>{
    if(provider==='douyin') { attempts++; throw Error('offline'); }
    return [{id:provider==='youtube'?'abcdefghijk':'BV0123456789',title:'Science',duration:600},
      {id:'BV0123456780',title:'Short',duration:12}];
  },['bilibili','douyin','youtube']);
  const items=await search('science');
  assert.deepEqual(items.map(i=>i.provider),['bilibili','youtube']);
  await search('science');
  assert.equal(attempts,1);
  const [first,second]=items.map(i=>i.id);
  const service=new SmartService({dataDir:dir,cacheDir:dir,cacheBusy:id=>id===second});
  service.audit=()=>{};
  service.config=normalizeConfig({});
  const old=new Date(Date.now()-3600000);
  for(const name of [`${first}.mp4`,`${second}.mp4`,`${first}.f137.mp4.part`,'family.mp4']) {
    const file=path.join(dir,name);
    fs.writeFileSync(file,'test');
    fs.utimesSync(file,old,old);
  }
  service.recordCacheDownload(first,4);
  service.touchCache(first);
  assert.equal(service.cacheIndex.entries[first].accessCount,2);
  service.cacheIndex.entries[first].lastAccessAt=old.getTime();
  await service.cleanupCache();
  assert.ok(!fs.existsSync(path.join(dir,first+'.mp4')));
  assert.ok(!fs.existsSync(path.join(dir,first+'.f137.mp4.part')));
  assert.ok(fs.existsSync(path.join(dir,second+'.mp4')));
  assert.ok(fs.existsSync(path.join(dir,'family.mp4')));
  await service.close();
}

async function main(tmp) {
  const data=path.join(tmp,'data'), cache=path.join(tmp,'cache'), media=path.join(tmp,'media');
  for (const dir of [data,cache,media]) fs.mkdirSync(dir);
  const port=crypto.randomInt(21000,45000);
  const url='https://media.example.invalid/sample.mp4';
  const id='link-'+crypto.createHash('sha1').update(url).digest('hex').slice(0,16);
  const link={id,url,mediaKind:'link',title:'Science',duration:600,ext:'mp4',
    verdict:{decision:'allow',ageMin:3,ageMax:16}};
  let downloads=0;
  const origin=require('node:http').createServer((request,response)=>{
    downloads++;
    if(request.headers.range==='bytes=5-10') {
      response.writeHead(206,{'content-type':'video/mp4','content-range':'bytes 5-10/11'});
      response.end('stream');
    } else {
      response.writeHead(200,{'content-type':'video/mp4'});
      response.end('test-stream');
    }
  });
  origin.listen(0,'127.0.0.1');
  await once(origin,'listening');
  const relayUrl=`http://127.0.0.1:${origin.address().port}/relay.mp4`;
  const relay={...link,url:relayUrl,id:'link-'+crypto.createHash('sha1').update(relayUrl).digest('hex').slice(0,16)};
  const put=(file,value)=>fs.writeFileSync(path.join(data,file+'.json'),JSON.stringify(value));
  put('config',{mediaAutoSync:false,mediaLinks:[link,relay],autoSearch:[{keyword:'test',lastRun:Date.now()}]});
  put('smart',{autoRecommend:false});
  put('playlist',[link,relay]);
  const token=crypto.randomUUID();
  const admin={'x-admin-token':token};
  const tv={'x-device-id':'test-tv-01','x-device-key':crypto.randomUUID()};
  const child=spawn(process.execPath,[path.resolve(__dirname,'../server/server.js')],{
    stdio:'inherit',env:{...process.env,NO_DOTENV:'1',PORT:port,ADMIN_TOKEN:token,PUBLIC_MODE:'1',
      ALLOW_PRIVATE_MEDIA_URLS:'1',
      DATA_DIR:data,CACHE_DIR:cache,MEDIA_DIR:media,CHROME_PROFILE_DIR:path.join(tmp,'chrome')}});
  async function api(route,headers={},body,status=200) {
    const response=await fetch(`http://127.0.0.1:${port}/api/${route}`,{
      method:body?'POST':'GET',headers:{'x-forwarded-proto':'https',...headers},body:body?JSON.stringify(body):undefined});
    const result=await response.json();
    assert.equal(response.status,status,route+' '+JSON.stringify(result));
    return result;
  }
  try {
    for(let i=0;i<60;i++){
      if(await fetch(`http://127.0.0.1:${port}/api/health`).catch(()=>null)) break;
      await sleep(200);
    }
    await api('health',{'x-forwarded-proto':'http'},null,403);
    assert.deepEqual(await api('health'),{ok:true});
    await api('playlist',{},null,403);
    assert.equal((await api('playlist',tv)).blockReason,'pairing');
    const {pairing}=await api('catalog',admin);
    assert.ok(pairing.locked);
    await api('pairing',admin,{...pairing.pending[0],required:false});
    assert.ok((await api('catalog',admin)).pairing.required);
    await api('catalog',tv,null,401);
    await api('playback/event',tv,{id,deviceId:'different-tv'},403);
    assert.equal((await api('playlist',tv)).items[0].id,id);
    const prepare='prepare/'+id+'?direct=1';
    assert.equal((await api(prepare,tv)).directUrl,url);
    assert.deepEqual(fs.readdirSync(cache),[]);
    assert.deepEqual(fs.readdirSync(media).filter(name=>name.endsWith('.mp4')),[]);
    assert.equal(downloads,0);
    const prepared=await api('prepare/'+relay.id+'?direct=1',tv);
    assert.equal(prepared.ok,true);
    assert.equal(downloads,0);
    const stream=await fetch(`http://127.0.0.1:${port}/api/video/${relay.id}`,{
      headers:{...tv,'x-forwarded-proto':'https',range:'bytes=5-10'}});
    assert.equal(stream.status,206);
    assert.equal(await stream.text(),'stream');
    assert.equal(downloads,1);
    assert.deepEqual(fs.readdirSync(cache),[]);
    assert.deepEqual(fs.readdirSync(path.join(media,'.downloads')),[]);
    await api('pairing',admin,{id:tv['x-device-id'],remove:true});
    await api(prepare,tv,null,403);
    await api('video/'+id,tv,null,403);
  } finally {
    origin.close();
    if(child.exitCode===null) {
      const exit=once(child,'exit');
      child.kill();
      await exit;
    }
  }
  await sourcesAndCache(tmp);
}

const tmp=fs.mkdtempSync(path.join(os.tmpdir(),'family-public-'));
main(tmp).then(()=>console.log('public-playback-smoke: ok'))
  .finally(()=>fs.rmSync(tmp,{recursive:true,force:true})).catch(error=>{
    console.error(error);
    process.exitCode=1;
  });
