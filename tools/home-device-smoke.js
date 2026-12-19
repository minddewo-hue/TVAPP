'use strict';
const {execFileSync} = require('node:child_process');
const {setTimeout:sleep} = require('node:timers/promises');
const assert = require('node:assert/strict');
const adb = (...args)=>execFileSync('adb',['-s',process.argv[2],...args],{encoding:'utf8',timeout:12000});
const ui = ()=>adb('exec-out','uiautomator','dump','/dev/tty');
const key = code=>adb('shell','input','keyevent',String(code));
function checkHome(xml) {
  const focus = xml.split('focused="true"')[1];
  assert.ok(focus && xml.includes('继续观看') && xml.includes('com.familytv.player.preview'));
  const fields = [...focus.matchAll(/ text="([^"]+)"/g)].map(m=>m[1]);
  assert.match(fields[2],/\d+:\d+ \//);
  return fields;
}
(async()=>{
  const start = checkHome(ui());
  console.log(start.slice(1,3));
  for(let n=1;n<=10;n++) {
    key(23);
    await sleep(n===1 ? 5000 : 800);
    const playing = ui();
    assert.ok(playing.includes('com.familytv.player.preview') && !playing.includes('继续观看'));
    key(4);
    await sleep(500);
    const fields=checkHome(ui());
    assert.equal(fields[1],start[1]);
    assert.notEqual(fields[2],start[2]);
    console.log(n,fields[2]);
  }
})();
