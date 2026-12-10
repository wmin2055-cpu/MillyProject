
const fs=require('fs'),path=require('path'),{spawn}=require('child_process');
const CHROME='/opt/data/pw-browsers/chromium-1255/chrome-linux64/chrome';
const DIR='/opt/data/mailops/docs/design/二期界面示意';
const port=9340;
const chrome=spawn(CHROME,['--headless=new','--disable-gpu','--no-sandbox','--disable-dev-shm-usage','--hide-scrollbars',`--remote-debugging-port=${port}`,'--user-data-dir=/tmp/cp5','about:blank'],{stdio:'ignore'});
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
(async()=>{
 let t=null; for(let i=0;i<50;i++){try{const r=await fetch(`http://127.0.0.1:${port}/json/list`);t=await r.json();break;}catch{await sleep(200);}}
 const ws=new WebSocket(t.find(x=>x.type==='page').webSocketDebuggerUrl);
 let seq=0;const pend=new Map();
 ws.addEventListener('message',ev=>{const m=JSON.parse(ev.data);if(m.id&&pend.has(m.id)){const p=pend.get(m.id);pend.delete(m.id);m.error?p.reject(new Error(JSON.stringify(m.error))):p.resolve(m.result);}});
 await new Promise((res,rej)=>{ws.addEventListener('open',res);ws.addEventListener('error',rej);});
 const send=(m,p={})=>{const id=++seq;ws.send(JSON.stringify({id,method:m,params:p}));return new Promise((resolve,reject)=>pend.set(id,{resolve,reject}));};
 await send('Page.enable');await send('Runtime.enable');
 const out={};
 for(const job of [{f:'detail.html',w:1366},{f:'detail.html',w:1280},{f:'detail.html',w:900}]){
  await send('Emulation.setDeviceMetricsOverride',{width:job.w,height:900,deviceScaleFactor:1,mobile:false});
  await send('Page.navigate',{url:'file://'+path.join(DIR,job.f)});
  await sleep(800);
  await send('Runtime.evaluate',{expression:`const st=document.createElement('style');st.textContent='.app-shell{height:auto!important}.app-main{overflow:visible!important}';document.head.appendChild(st);`});
  await sleep(200);
  const {result}=await send('Runtime.evaluate',{returnByValue:true,expression:`(()=>{
    const rows=[...document.querySelectorAll('.tbl tbody tr')];
    const left=document.querySelector('.detail-grid > .page-card').getBoundingClientRect();
    const right=document.querySelector('.detail-grid > div:last-child').getBoundingClientRect();
    const tbl=document.querySelector('.tbl');
    return {rows:rows.length, rowH:rows.map(r=>Math.round(r.getBoundingClientRect().height)),
      leftBottom:Math.round(left.bottom), rightBottom:Math.round(right.bottom), gap:Math.round(right.bottom-left.bottom),
      tblW:tbl.clientWidth, tblScroll:tbl.scrollWidth,
      th:[...document.querySelectorAll('.tbl thead th')].map(e=>Math.round(e.getBoundingClientRect().width)),
      docH:document.documentElement.scrollHeight, hasHoriz:document.documentElement.scrollWidth>document.documentElement.clientWidth,
      clipped:[...document.querySelectorAll('.err-msg-text')].filter(e=>e.scrollWidth>e.clientWidth+1).length};
  })()`});
  out[job.w]=result.value;
 }
 ws.close();chrome.kill();
 console.log(JSON.stringify(out,null,2));process.exit(0);
})().catch(e=>{console.error(e);try{chrome.kill()}catch{};process.exit(1);});
