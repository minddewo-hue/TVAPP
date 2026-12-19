'use strict';
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const root = path.resolve(__dirname,'..');
const dir = path.join(root,'build','preview-data');
const backup = path.join(root,'build','preview-backup');
if (!fs.existsSync(dir)) {
  fs.mkdirSync(backup,{recursive:true});
  for (const name of ['config','smart','devices','progress','watch','playlist','reviews','history']) {
    const file = name+'.json';
    fs.copyFileSync(path.join(root,'server','data',file),path.join(backup,file),fs.constants.COPYFILE_EXCL);
  }
  fs.cpSync(backup,dir,{recursive:true});
  for (const file of fs.readdirSync(backup)) {
    assert.deepEqual(fs.readFileSync(path.join(backup,file)),fs.readFileSync(path.join(dir,file)));
  }
  for (const [name,settings] of Object.entries({
    config:{autoSearch:[],mediaAutoSync:false,subscriptions:[]},
    smart:{autoRecommend:false}
  })) {
    const file = path.join(dir,name+'.json');
    fs.writeFileSync(file,JSON.stringify({...JSON.parse(fs.readFileSync(file)),...settings}));
  }
}
const safe = path.join(dir,'media','safe');
if (!fs.existsSync(safe)) fs.cpSync(path.join(root,'server','media','safe'),safe,{recursive:true});
Object.assign(process.env,{PORT:'18788',DATA_DIR:dir,CACHE_DIR:path.join(dir,'cache'),
  CHROME_PROFILE_DIR:path.join(dir,'chrome'),CHROME_PORT:'19254',
  MEDIA_DIR:path.join(dir,'media'),LLM_API_KEY:''});
require('../server/server');
