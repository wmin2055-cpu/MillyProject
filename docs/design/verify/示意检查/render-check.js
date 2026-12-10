/**
 * 用真实 Chromium 渲染示意页，检查：
 *  1) 无 JS 错误、无外部资源加载失败（示意图必须完全离线可用）
 *  2) 1366×768 / 1280×800 / 900×900 下的横向溢出
 *  3) 关键元素尺寸（登录卡宽、明细表宽、统计卡是否一行）
 *  4) 输出截图
 * 用法：/opt/data/pw-browsers/chromium-1255/chrome-linux64/chrome --headless ... 由 CDP 驱动
 */
const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');

const CHROME = '/opt/data/pw-browsers/chromium-1255/chrome-linux64/chrome';
const DIR = '/opt/data/mailops/docs/design/二期界面示意';
const OUT = '/tmp/design-shots';
fs.mkdirSync(OUT, { recursive: true });

const pages = ['index.html', 'login.html', 'detail.html', 'detail-viewer.html'];
const viewports = [
  { name: '1366x768', width: 1366, height: 768 },
  { name: '1280x800', width: 1280, height: 800 },
  { name: '900x900', width: 900, height: 900 }
];

const port = 9333;
const chrome = spawn(CHROME, [
  '--headless=new', '--disable-gpu', '--no-sandbox', '--disable-dev-shm-usage',
  '--hide-scrollbars', `--remote-debugging-port=${port}`,
  '--user-data-dir=/tmp/chrome-profile-design',
  'about:blank'
], { stdio: 'ignore' });

function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }

async function getJSON(p) {
  const r = await fetch(`http://127.0.0.1:${port}${p}`);
  return r.json();
}

async function main() {
  // 等 CDP 起来
  let targets = null;
  for (let i = 0; i < 50; i++) {
    try { targets = await getJSON('/json/list'); break; } catch { await sleep(200); }
  }
  if (!targets) throw new Error('CDP 未启动');

  const wsUrl = targets.find(t => t.type === 'page').webSocketDebuggerUrl;
  const ws = new WebSocket(wsUrl);
  let seq = 0;
  const pending = new Map();
  const events = [];

  ws.addEventListener('message', ev => {
    const msg = JSON.parse(ev.data);
    if (msg.id && pending.has(msg.id)) {
      const { resolve, reject } = pending.get(msg.id);
      pending.delete(msg.id);
      msg.error ? reject(new Error(JSON.stringify(msg.error))) : resolve(msg.result);
    } else if (msg.method) {
      events.push(msg);
    }
  });

  await new Promise((res, rej) => {
    ws.addEventListener('open', res);
    ws.addEventListener('error', rej);
  });

  function send(method, params = {}) {
    const id = ++seq;
    ws.send(JSON.stringify({ id, method, params }));
    return new Promise((resolve, reject) => pending.set(id, { resolve, reject }));
  }

  await send('Page.enable');
  await send('Runtime.enable');
  await send('Log.enable');
  await send('Console.enable');

  const report = [];

  for (const vp of viewports) {
    await send('Emulation.setDeviceMetricsOverride', {
      width: vp.width, height: vp.height, deviceScaleFactor: 1, mobile: false
    });

    for (const page of pages) {
      events.length = 0;
      const url = 'file://' + path.join(DIR, page);
      await send('Page.navigate', { url });
      await sleep(900);   // 等 DOMContentLoaded + icons.js 注入

      // 收集本次导航的错误
      const consoleErrs = [];
      const netFails = [];
      for (const e of events) {
        if (e.method === 'Runtime.exceptionThrown') {
          consoleErrs.push(e.params.exceptionDetails.text + ' ' +
            (e.params.exceptionDetails.exception?.description || ''));
        }
        if (e.method === 'Runtime.consoleAPICalled' && e.params.type === 'error') {
          consoleErrs.push(e.params.args.map(a => a.value || a.description).join(' '));
        }
        if (e.method === 'Log.entryAdded' && e.params.entry.level === 'error') {
          // file:// 加载失败会走这里
          netFails.push(e.params.entry.text + ' ' + (e.params.entry.url || ''));
        }
      }

      const { result } = await send('Runtime.evaluate', {
        returnByValue: true,
        expression: `(() => {
          const de = document.documentElement;
          const out = {
            file: ${JSON.stringify(page)},
            viewport: ${JSON.stringify(vp.name)},
            scrollWidth: de.scrollWidth,
            clientWidth: de.clientWidth,
            bodyScrollWidth: document.body.scrollWidth,
            hasHorizScroll: de.scrollWidth > de.clientWidth,
            title: document.title,
            // 图标是否注入成功（<i data-icon> 内应有 svg）
            iconsTotal: document.querySelectorAll('i[data-icon]').length,
            iconsRendered: document.querySelectorAll('i[data-icon] svg').length,
            // 外部资源引用（应为 0，全部离线）
            extRefs: [...document.querySelectorAll('link[href],script[src],img[src]')]
              .map(e => e.getAttribute('href') || e.getAttribute('src'))
              .filter(u => u && /^(https?:)?\\/\\//.test(u)).length
          };
          const card = document.querySelector('.login-card');
          if (card) { const r = card.getBoundingClientRect();
            out.loginCard = { w: Math.round(r.width), h: Math.round(r.height),
              padding: getComputedStyle(card).padding,
              radius: getComputedStyle(card).borderRadius }; }
          const tbl = document.querySelector('.tbl');
          if (tbl) {
            const r = tbl.getBoundingClientRect();
            const cardBox = tbl.closest('.page-card').getBoundingClientRect();
            out.table = { w: Math.round(r.width), cardInner: Math.round(cardBox.width - 40),
              overflowX: tbl.scrollWidth > Math.ceil(r.width) + 1,
              colWidths: [...tbl.querySelectorAll('col')].map(c =>
                Math.round(tbl.getBoundingClientRect().width * 0)) };
            out.tableColWidths = [...tbl.querySelectorAll('thead th')].map(th =>
              Math.round(th.getBoundingClientRect().width));
          }
          const stats = document.querySelectorAll('.stat-card');
          if (stats.length) {
            const tops = [...stats].map(s => Math.round(s.getBoundingClientRect().top));
            const widths = [...stats].map(s => Math.round(s.getBoundingClientRect().width));
            out.statCards = { count: stats.length, perRow: tops.filter(t => t === tops[0]).length,
              widths: widths, top: tops[0] };
          }
          const sb = document.querySelector('.app-sidebar');
          if (sb) { const r = sb.getBoundingClientRect();
            out.sidebar = { w: Math.round(r.width), h: Math.round(r.height) }; }
          const main = document.querySelector('.app-main');
          if (main) { const r = main.getBoundingClientRect();
            out.main = { w: Math.round(r.width), padding: getComputedStyle(main).padding }; }
          out.missingIconNames = [...document.querySelectorAll('i[data-icon]')]
            .filter(i => !i.querySelector('svg'))
            .map(i => i.getAttribute('data-icon'));
          return out;
        })()`
      });

      const data = result.value;
      data.consoleErrors = consoleErrs;
      data.netFailures = netFails;
      report.push(data);

      // 截图
      if (vp.name === '1366x768' || page === 'login.html') {
        const shotName = `${page.replace('.html', '')}-${vp.name}.png`;
        const { data: b64 } = await send('Page.captureScreenshot', { format: 'png', captureBeyondViewport: true });
        fs.writeFileSync(path.join(OUT, shotName), Buffer.from(b64, 'base64'));
        data.screenshot = path.join(OUT, shotName);
      }
    }
  }

  ws.close();
  chrome.kill();
  fs.writeFileSync('/tmp/design-render-report.json', JSON.stringify(report, null, 2));
  console.log(JSON.stringify(report, null, 2));
  process.exit(0);
}

main().catch(e => { console.error('FATAL', e); try { chrome.kill(); } catch {} process.exit(1); });
