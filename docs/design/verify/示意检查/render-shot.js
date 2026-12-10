// 把视口高度设为整页高度后整屏截图（最稳的方式，不依赖 captureBeyondViewport）
const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');
const CHROME = '/opt/data/pw-browsers/chromium-1255/chrome-linux64/chrome';
const DIR = '/opt/data/mailops/docs/design/二期界面示意';
const port = 9336;
const chrome = spawn(CHROME, ['--headless=new','--disable-gpu','--no-sandbox','--disable-dev-shm-usage',
  '--hide-scrollbars',`--remote-debugging-port=${port}`,'--user-data-dir=/tmp/chrome-profile-design4','about:blank'],{stdio:'ignore'});
const sleep = ms => new Promise(r=>setTimeout(r,ms));
async function main(){
  let t=null;
  for(let i=0;i<50;i++){ try{ const r=await fetch(`http://127.0.0.1:${port}/json/list`); t=await r.json(); break;}catch{await sleep(200);} }
  const ws=new WebSocket(t.find(x=>x.type==='page').webSocketDebuggerUrl);
  let seq=0; const pend=new Map();
  ws.addEventListener('message',ev=>{const m=JSON.parse(ev.data); if(m.id&&pend.has(m.id)){const p=pend.get(m.id);pend.delete(m.id);m.error?p.reject(new Error(JSON.stringify(m.error))):p.resolve(m.result);}});
  await new Promise((res,rej)=>{ws.addEventListener('open',res);ws.addEventListener('error',rej);});
  const send=(method,params={})=>{const id=++seq;ws.send(JSON.stringify({id,method,params}));return new Promise((resolve,reject)=>pend.set(id,{resolve,reject}));};
  await send('Page.enable'); await send('Runtime.enable');

  const jobs=[
    {page:'login.html', width:1366, name:'login-full-1366'},
    {page:'detail.html', width:1366, name:'detail-full-1366'},
    {page:'detail.html', width:1280, name:'detail-full-1280'},
    {page:'detail-viewer.html', width:1366, name:'detail-viewer-full-1366'},
    {page:'index.html', width:1366, name:'index-full-1366'},
    {page:'detail.html', width:900, name:'detail-full-900'},
    {page:'login.html', width:390, name:'login-full-390'},
  ];
  for(const j of jobs){
    await send('Emulation.setDeviceMetricsOverride',{width:j.width,height:900,deviceScaleFactor:1,mobile:false});
    await send('Page.navigate',{url:'file://'+path.join(DIR,j.page)});
    await sleep(800);
    // 解掉 100vh / overflow 限制，让页面自然展开
    await send('Runtime.evaluate',{expression:`
      const st=document.createElement('style');
      st.textContent='.app-shell{height:auto!important;min-height:0!important}.app-main{overflow:visible!important}body{overflow:visible!important}';
      document.head.appendChild(st);`});
    await sleep(250);
    const {result}=await send('Runtime.evaluate',{returnByValue:true,expression:'Math.ceil(document.documentElement.scrollHeight)'});
    const H=result.value;
    await send('Emulation.setDeviceMetricsOverride',{width:j.width,height:H,deviceScaleFactor:1,mobile:false});
    await sleep(350);
    const {data:b64}=await send('Page.captureScreenshot',{format:'png'});
    fs.writeFileSync(`/tmp/design-shots/${j.name}.png`,Buffer.from(b64,'base64'));
    console.log(j.name, 'w='+j.width, 'h='+H);
  }
  ws.close(); chrome.kill();
  process.exit(0);
}
main().catch(e=>{console.error(e);try{chrome.kill();}catch{}process.exit(1);});