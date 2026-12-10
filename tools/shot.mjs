// Drives the running playground in headless Chrome and screenshots it: sends each prompt through
// the page, clicks Allow when a turn pauses for confirmation, and waits for the answer. It also
// checks the page: it prints console errors and exits 1 if there were any.
//
//   node tools/shot.mjs out.png "prompt one" ["prompt two" ...]
//
// Prompts starting with "doctor:", "reviewer:" or "librarian:" pick that agent instead of the router.
// Needs Node 22+ (built-in WebSocket) and google-chrome (or CHROME=/path/to/chrome).
// SHOT_WIDTH (default 1440) and SHOT_URL (default http://localhost:8080/) adjust it.
import {spawn} from 'node:child_process';
import {mkdtempSync, writeFileSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';

const [out = 'docs/playground.png', ...prompts] = process.argv.slice(2);
const url = process.env.SHOT_URL ?? 'http://localhost:8080/';
const width = Number(process.env.SHOT_WIDTH ?? 1440);
const port = 9300 + Math.floor(Math.random() * 600);
const profile = mkdtempSync(join(tmpdir(), 'playground-shot-'));
const chrome = spawn(process.env.CHROME ?? 'google-chrome', ['--headless=new', `--remote-debugging-port=${port}`,
  `--user-data-dir=${profile}`, `--window-size=${width},1000`, '--hide-scrollbars', '--force-device-scale-factor=2', 'about:blank'],
  {stdio: 'ignore'});
const sleep = ms => new Promise(r => setTimeout(r, ms));

let ws, id = 0;
const pending = new Map(), errors = [];
const send = (method, params = {}) => new Promise(res => { const i = ++id; pending.set(i, res); ws.send(JSON.stringify({id: i, method, params})); });
const evaluate = async expr => (await send('Runtime.evaluate', {expression: expr, returnByValue: true, awaitPromise: true})).result?.result?.value;

try {
  let target;
  for (let i = 0; i < 50 && !target; i++) {
    try { target = (await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()).find(t => t.type === 'page'); } catch { await sleep(200); }
  }
  ws = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise(r => ws.onopen = r);
  ws.onmessage = m => {
    const d = JSON.parse(m.data);
    if (d.id && pending.has(d.id)) { pending.get(d.id)(d); pending.delete(d.id); }
    if (d.method === 'Runtime.exceptionThrown') errors.push(d.params.exceptionDetails.exception?.description ?? d.params.exceptionDetails.text);
    if (d.method === 'Runtime.consoleAPICalled' && d.params.type === 'error') errors.push(d.params.args.map(a => a.value ?? a.description).join(' '));
    if (d.method === 'Log.entryAdded' && d.params.entry.level === 'error') errors.push(d.params.entry.text + ' ' + (d.params.entry.url ?? ''));
  };
  await send('Runtime.enable'); await send('Log.enable'); await send('Page.enable');
  await send('Page.navigate', {url});
  await sleep(2500);

  for (const [n, raw] of prompts.entries()) {
    const m = raw.match(/^(doctor|reviewer|librarian):\s*([\s\S]*)$/);
    const agent = m ? {doctor: 'JVM_DOCTOR', reviewer: 'CODE_REVIEWER', librarian: 'JEP_LIBRARIAN'}[m[1]] : '';
    const text = m ? m[2] : raw;
    await evaluate(`(() => {
      document.querySelector('input[name=agent][value="${agent}"]').checked = true;
      document.querySelector('#message').value = ${JSON.stringify(text)};
      document.querySelector('#composer').requestSubmit();
    })()`);
    const start = Date.now();
    for (;;) {
      await sleep(1000);
      const state = await evaluate(`(() => {
        const t = document.querySelectorAll('.turn')[${n}];
        if (!t) return 'waiting';
        const allow = t.querySelector('.confirm .allow:not([disabled])');
        if (allow) { allow.click(); return 'approved'; }
        if (t.querySelector('.error')) return 'error';
        return t.querySelector('.metrics').children.length ? 'done' : 'running';
      })()`);
      if (state === 'approved') console.log(`  turn ${n + 1}: approved a gated tool call`);
      if (state === 'done' || state === 'error') { console.log(`turn ${n + 1}: ${state} in ${((Date.now() - start) / 1000).toFixed(0)} s`); break; }
      if (Date.now() - start > 600_000) { console.log(`turn ${n + 1}: timed out`); break; }
    }
  }
  await sleep(1500);
  const height = await evaluate('document.documentElement.scrollHeight');
  await send('Emulation.setDeviceMetricsOverride', {width, height, deviceScaleFactor: 2, mobile: false});
  await sleep(800);
  const shot = await send('Page.captureScreenshot', {format: 'png', captureBeyondViewport: true});
  writeFileSync(out, Buffer.from(shot.result.data, 'base64'));
  console.log(`wrote ${out} (${width} x ${height})`);
  const overflow = await evaluate('document.documentElement.scrollWidth > window.innerWidth');
  if (overflow) errors.push('the page scrolls horizontally');
} finally {
  ws?.close();
  chrome.kill();
  await sleep(300);
  rmSync(profile, {recursive: true, force: true});
}
if (errors.length) { console.error('page errors:\n  ' + errors.join('\n  ')); process.exit(1); }
