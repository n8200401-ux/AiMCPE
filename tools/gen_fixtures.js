// Renders phone-sized screenshots of chess boards used as test fixtures.
// Usage: node tools/gen_fixtures.js <node_modules dir> <output dir>
const { chromium } = require('playwright');
const http = require('http'), fs = require('fs'), path = require('path');
const [nm, out] = process.argv.slice(2);
const MIME = { '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.html': 'text/html' };

const lichess = (fen, orientation, lastMove) => `<!doctype html><meta charset=utf8>
<link rel=stylesheet href=/chessground/assets/chessground.base.css>
<link rel=stylesheet href=/chessground/assets/chessground.brown.css>
<link rel=stylesheet href=/chessground/assets/chessground.cburnett.css>
<style>body{margin:0;background:#161512;color:#bbb;font:40px sans-serif}
.bar{height:150px;background:#262421;display:flex;align-items:center;padding:0 40px;justify-content:space-between}
#b{width:1080px;height:1080px;margin-top:330px}.clock{background:#fff;color:#000;padding:10px 30px}</style>
<div class=bar><span>☰ lichess.org</span><span>⚙</span></div>
<div class=bar style="margin-top:20px;background:none"><span>● Opponent 1820</span><span class=clock>04:31</span></div>
<div id=b></div>
<div class=bar style="background:none"><span>● Me 1805</span><span class=clock>05:02</span></div>
<script type=module>import {Chessground} from '/chessground/dist/chessground.min.js';
Chessground(document.getElementById('b'),{fen:'${fen}',orientation:'${orientation}',coordinates:true,
 lastMove:${JSON.stringify(lastMove || [])},animation:{enabled:false}});window.done=1</script>`;

const green = (fen, orientation, lastMove) => {
  const rows = fen.split(' ')[0].split('/').map(r => r.replace(/\d/g, d => ' '.repeat(+d)));
  let cells = '';
  for (let r = 0; r < 8; r++) for (let c = 0; c < 8; c++) {
    const rr = orientation === 'white' ? r : 7 - r, cc = orientation === 'white' ? c : 7 - c;
    const p = rows[rr][cc], name = 'abcdefgh'[cc] + (8 - rr);
    const hl = (lastMove || []).includes(name);
    const id = p === ' ' ? '' : (p === p.toUpperCase() ? 'w' : 'b') + p.toLowerCase();
    cells += `<div class="c ${(r + c) % 2 ? 'd' : 'l'} ${hl ? 'h' : ''}">` +
      (c === 0 ? `<i class=n>${8 - rr}</i>` : '') + (r === 7 ? `<i class=f>${'abcdefgh'[cc]}</i>` : '') +
      (id ? `<svg viewBox="0 0 40 40"><use href="/cm-chessboard/assets/pieces/staunty.svg#${id}"/></svg>` : '') + '</div>';
  }
  return `<!doctype html><meta charset=utf8><style>body{margin:0;background:#302e2b;color:#ddd;font:36px sans-serif}
.top{height:412px;padding:30px}#b{margin-left:11px;width:1058px;height:1058px;display:grid;grid-template-columns:repeat(8,1fr)}
.c{position:relative}.l{background:#ebecd0}.d{background:#739552}.l.h{background:#f5f682}.d.h{background:#b9ca43}
.c svg{position:absolute;inset:0;width:100%;height:100%}.c i{position:absolute;font:bold 26px sans-serif;font-style:normal}
.n{left:6px;top:4px}.f{right:6px;bottom:4px}.l i{color:#739552}.d i{color:#ebecd0}</style>
<div class=top>Play Chess<br><br>Opponent (1500) ♟♟</div><div id=b>${cells}</div><div class=top>Me (1490)</div><script>window.done=1</script>`;
};

const START = 'rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR';
const RUY = 'r1bqkbnr/1ppp1ppp/p1n5/1B2p3/4P3/5N2/PPPP1PPP/RNBQK2R';   // white to move, last a7a6
const MID = '2kr3r/ppp2ppp/2n1bn2/2b1p3/4P1q1/2NP1NP1/PPP2PBP/R1BQ1RK1'; // black to move, last g2g3
const END = '8/5pk1/6p1/3Q4/8/6P1/5PK1/3r4';                             // white to move, last d8d1
const scenes = {
  lichess_start_w: lichess(START, 'white'), lichess_start_b: lichess(START, 'black'),
  lichess_ruy_w: lichess(RUY, 'white', ['a7', 'a6']), lichess_ruy_b: lichess(RUY, 'black', ['a7', 'a6']),
  lichess_mid_b: lichess(MID, 'black', ['g2', 'g3']), lichess_end_w: lichess(END, 'white', ['d8', 'd1']),
  green_start_w: green(START, 'white'), green_start_b: green(START, 'black'),
  green_ruy_w: green(RUY, 'white', ['a7', 'a6']), green_mid_b: green(MID, 'black', ['g2', 'g3']),
  green_end_w: green(END, 'white', ['d8', 'd1']),
};

(async () => {
  const srv = http.createServer((q, s) => {
    const u = q.url.split('?')[0];
    if (u.startsWith('/scene/')) { s.writeHead(200, { 'content-type': 'text/html' }); return s.end(scenes[u.slice(7)]); }
    fs.readFile(path.join(nm, u), (e, d) => { s.writeHead(e ? 404 : 200, { 'content-type': MIME[path.extname(u)] || 'text/plain' }); s.end(d); });
  }).listen(0);
  const port = srv.address().port;
  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 1080, height: 2000 }, deviceScaleFactor: 1 });
  for (const name of Object.keys(scenes)) {
    await page.goto(`http://localhost:${port}/scene/${name}`);
    await page.waitForFunction('window.done'); await page.waitForTimeout(300);
    await page.screenshot({ path: path.join(out, name + '.png') });
  }
  await browser.close(); srv.close();
})();
