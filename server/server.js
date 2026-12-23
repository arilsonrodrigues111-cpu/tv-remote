// TV Remote relay: ponte entre os agentes (TV Box) e o painel web.
// Agentes e painel conectam SAINDO para este servidor, então só ele precisa estar acessível.
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');

const PORT = parseInt(process.env.PORT || '8080', 10);
// Token opcional dos agentes (embutido no APK). Sem ele, qualquer agente pode se registrar,
// mas só o painel (com senha) consegue ver ou controlar qualquer coisa.
const AGENT_TOKEN = process.env.AGENT_TOKEN || '';
const DATA_DIR = process.env.DATA_DIR || path.join(__dirname, 'data');
const APK_DIR = path.join(DATA_DIR, 'apks');
const FILES_DIR = path.join(DATA_DIR, 'files');
const MAX_UPLOAD = parseInt(process.env.MAX_UPLOAD_MB || '500', 10) * 1024 * 1024;
const APK_TTL_H = parseInt(process.env.APK_TTL_HOURS || '72', 10);
fs.mkdirSync(APK_DIR, { recursive: true });
fs.mkdirSync(FILES_DIR, { recursive: true });
const log = (...a) => console.log(new Date().toISOString(), ...a);
const vpn = require('./vpn')({ DATA_DIR, log });

// Senha do painel: variável TOKEN, ou criada no primeiro acesso ao painel (salva como hash em DATA_DIR/admin.json)
const ADMIN_FILE = path.join(DATA_DIR, 'admin.json');
const sha = (s) => crypto.createHash('sha256').update(String(s)).digest('hex');
let adminHash = process.env.TOKEN ? sha(process.env.TOKEN) : (fs.existsSync(ADMIN_FILE) ? JSON.parse(fs.readFileSync(ADMIN_FILE, 'utf8')).hash : null);
if (!adminHash) console.warn('[!] Senha do painel ainda não definida: abra o painel para criar.');

const safeEq = (a, b) => {
  const x = Buffer.from(String(a || '')), y = Buffer.from(String(b || ''));
  return x.length === y.length && crypto.timingSafeEqual(x, y);
};
const tokOf = (req, url) => url.searchParams.get('token') || req.headers['x-token'];
const authOk = (req, url) => !!adminHash && !!tokOf(req, url) && safeEq(sha(tokOf(req, url)), adminHash);
const agentOk = (req, url) => !AGENT_TOKEN || safeEq(tokOf(req, url), AGENT_TOKEN) || authOk(req, url);

// ---------- cadastro de clientes (número fixo por TV + nome dado no painel) ----------
const CLIENTS_FILE = path.join(DATA_DIR, 'clients.json');
let clients = {}; // id -> { num, name, notes, model, android, agentVersion, firstSeen, lastSeen }
try { clients = JSON.parse(fs.readFileSync(CLIENTS_FILE, 'utf8')); } catch {}
let saveTimer = null;
function saveClients() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => fs.writeFile(CLIENTS_FILE + '.tmp', JSON.stringify(clients, null, 1), (e) => { if (!e) fs.rename(CLIENTS_FILE + '.tmp', CLIENTS_FILE, () => {}); }), 300);
}
// maior número já usado (cliente apagado não devolve o número para outra TV)
const SEQ_FILE = path.join(DATA_DIR, 'seq.json');
let lastNum = 0;
try { lastNum = JSON.parse(fs.readFileSync(SEQ_FILE, 'utf8')).last || 0; } catch {}
// servidor novo sem dados: SEQ_MIN reserva os números que as TVs antigas ainda vão trazer de volta
lastNum = Math.max(lastNum, parseInt(process.env.SEQ_MIN || '0', 10) || 0);
/**
 * Cliente da TV. Se o cadastro não existe aqui (servidor recriado), a TV devolve o número que já tinha;
 * nome e apps da VPN vêm junto a partir do app 2.5.37 (restoreFrom).
 */
function clientFor(id, info) {
  const old = info && Number.isInteger(info.clientNum) && info.clientNum > 0 && info.clientNum < 100000 ? info.clientNum : 0;
  if (!clients[id] && old && !Object.values(clients).some((c) => c.num === old)) {
    if (old > lastNum) { lastNum = old; try { fs.writeFileSync(SEQ_FILE, JSON.stringify({ last: lastNum })); } catch {} }
    clients[id] = { num: old, name: '', notes: '', firstSeen: Date.now(), pending: true };
    log('cliente recuperado da TV nº', old, id);
  }
  if (!clients[id]) {
    const next = Math.max(lastNum, Object.values(clients).reduce((m, c) => Math.max(m, c.num || 0), 0)) + 1;
    lastNum = next; try { fs.writeFileSync(SEQ_FILE, JSON.stringify({ last: lastNum })); } catch {}
    clients[id] = { num: next, name: '', notes: '', firstSeen: Date.now(), ...(old ? { pending: true } : {}) }; // número repetido: ainda recupera o nome
    log('novo cliente nº', next, id);
  }
  return clients[id];
}

/** Cadastro recuperado (pending): completa com o que a TV guardou. Devolve true quando terminou. */
function restoreFrom(id, info) {
  const c = clients[id];
  if (!c || !c.pending || typeof info.clientName !== 'string') return false; // app antigo não informa o nome
  if (!c.name) c.name = info.clientName.slice(0, 80).trim();
  delete c.pending;
  if (info.vpnKeep && !vpn.known(id)) vpn.set(id, true, String(info.vpnKeep).split(','));
  log('dados recuperados da TV nº', c.num, c.name);
  return true;
}

// ---------- manutenção automática (1x por dia, quando a TV fica online) ----------
// 1) desliga o Play Protect (app 2.5.36+, com controle ou Modo avançado); 2) atualiza o TechSolutions se estiver antigo.
// APP_BUILD = build do agent.apk servido em /agent.apk — SUBIR a cada versão nova do app.
const APP_BUILD = Number(process.env.APP_BUILD) || 37;
const AUTO_FILE = path.join(DATA_DIR, 'auto.json');
let auto = { on: true };
try { auto = { ...auto, ...JSON.parse(fs.readFileSync(AUTO_FILE, 'utf8')) }; } catch {}
function saveAuto() { try { fs.writeFileSync(AUTO_FILE, JSON.stringify(auto)); } catch {} }
const today = () => new Date(Date.now() - 3 * 3600e3).toISOString().slice(0, 10); // dia no horário de Brasília
function autoStatus(id, msg, level = 'info') {
  const out = JSON.stringify({ type: 'status', level, msg: 'Automático: ' + msg, device: id });
  for (const p of panels) if (p.readyState === 1) p.send(out);
  log('auto', id, msg);
}
function autoRun(id, a) {
  if (!auto.on || agents.get(id) !== a) return;
  const c = clients[id]; if (!c || c.hideHash) return; // aparelho escondido fica fora
  const i = a.info, d = today(), tag = 'TV ' + String(c.num || '').padStart(4, '0');
  let ppSent = false;
  if ((i.build || 0) >= 36 && i.ppGms && i.pp !== 'off' && (i.accessibility || i.selfFix) && c.autoPP !== d) {
    c.autoPP = d; saveClients();
    sendJson(a.ws, { type: 'playProtect', on: false });
    autoStatus(id, tag + ': desativando o Play Protect');
    ppSent = true;
  }
  if ((i.build || 0) < APP_BUILD && c.autoUpd !== d) {
    c.autoUpd = d; saveClients();
    const go = () => {
      clearTimeout(a.ppTimer); a.ppDone = null;
      if (agents.get(id) !== a) return;
      sendJson(a.ws, { type: 'selfUpdate' });
      autoStatus(id, `${tag}: atualizando o app (v2.5.${i.build || '?'} → v2.5.${APP_BUILD})`);
    };
    // atualiza assim que a TV responder que terminou o Play Protect (no máx. 40 s); sem Play Protect, na hora
    if (ppSent) { a.ppDone = go; a.ppTimer = setTimeout(go, 40000); } else go();
  }
}

// TVs apagadas pelo painel (cliente que não é mais atendido): não conseguem mais se conectar.
const BLOCKED_FILE = path.join(DATA_DIR, 'blocked.json');
let blocked = {}; // id -> { num, name, model, at }
try { blocked = JSON.parse(fs.readFileSync(BLOCKED_FILE, 'utf8')); } catch {}
function saveBlocked() { fs.writeFile(BLOCKED_FILE + '.tmp', JSON.stringify(blocked, null, 1), (e) => { if (!e) fs.rename(BLOCKED_FILE + '.tmp', BLOCKED_FILE, () => {}); }); }
function blockedList() { return Object.entries(blocked).map(([id, b]) => ({ id, ...b })).sort((x, y) => (y.at || 0) - (x.at || 0)); }

// Aplicativo de streaming padrão (botão "INSTALAR APLICATIVO DE STREAMING"): um APK só, guardado no volume de dados.
const STREAM_APK = path.join(DATA_DIR, 'streaming.apk');
const STREAM_META = path.join(DATA_DIR, 'streaming.json');
let streaming = null; // { name, size, at }
try { if (fs.existsSync(STREAM_APK)) streaming = JSON.parse(fs.readFileSync(STREAM_META, 'utf8')); } catch {}
if (!streaming && fs.existsSync(STREAM_APK)) streaming = { name: 'streaming.apk', size: fs.statSync(STREAM_APK).size, at: fs.statSync(STREAM_APK).mtimeMs };

// ---------- estado ----------
/** id -> { ws, info, watchers:Set<ws> } */
const agents = new Map();
const panels = new Set();

function deviceList() {
  const out = [];
  for (const [id, c] of Object.entries(clients)) {
    const a = agents.get(id);
    out.push({ id, num: c.num, client: c.name || '', notes: c.notes || '', hideHash: c.hideHash || '', online: !!a, lastSeen: c.lastSeen,
      model: c.model, android: c.android, agentVersion: c.agentVersion,
      ...(a ? a.info : {}), ...vpn.infoFor(id), watchers: a ? a.watchers.size : 0 });
  }
  // agentes antigos sem cadastro (não deve acontecer, mas por garantia)
  for (const [id, a] of agents) if (!clients[id]) out.push({ id, ...a.info, online: true, watchers: a.watchers.size });
  return out.sort((x, y) => (y.online - x.online) || ((x.num || 0) - (y.num || 0)));
}
function broadcastDevices() {
  const msg = JSON.stringify({ type: 'devices', list: deviceList(), streaming, blocked: blockedList(), vpn: vpn.serverInfo(), appBuild: APP_BUILD, autoOn: auto.on });
  for (const p of panels) if (p.readyState === 1) p.send(msg);
}
function sendJson(ws, obj) { if (ws && ws.readyState === 1) ws.send(JSON.stringify(obj)); }
function updateStream(id) {
  const a = agents.get(id);
  // imagem só sai da TV se algum painel estiver assistindo e sem pausa
  if (a) sendJson(a.ws, { type: 'stream', on: [...a.watchers].some((p) => !p.paused) });
}

// ---------- HTTP ----------
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.svg': 'image/svg+xml', '.apk': 'application/vnd.android.package-archive' };

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x');
  const p = url.pathname;

  // Servidor VPN de casa (container tv-vpn) sincroniza a lista de TVs liberadas.
  if (p === '/vpn/sync' && req.method === 'POST') {
    if (!vpn.secretOk(req.headers['x-vpn-secret'])) { res.writeHead(401); return res.end('unauthorized'); }
    let body = '';
    req.on('data', (c) => { body += c; if (body.length > 512 * 1024) req.destroy(); });
    req.on('end', () => {
      const q = Object.fromEntries(url.searchParams);
      if (!q.ip) q.ip = String(req.headers['cf-connecting-ip'] || '').trim();
      const r = vpn.sync(q, body);
      res.writeHead(200, { 'content-type': 'text/plain', 'cache-control': 'no-store' }); res.end(r.text);
      if (r.changed) for (const [id, a] of agents) if (vpn.has(id)) sendJson(a.ws, vpn.cmdFor(id));
      vpnTick();
    });
    return;
  }

  // Upload de APK (corpo bruto). Painel envia com header X-Token.
  if (p === '/api/upload' && req.method === 'POST') {
    if (!authOk(req, url)) { res.writeHead(401); return res.end('unauthorized'); }
    const orig = (url.searchParams.get('name') || 'app.apk').replace(/[^\w.\-]+/g, '_').slice(0, 100);
    const file = `${Date.now()}-${crypto.randomBytes(16).toString('hex')}-${orig.endsWith('.apk') ? orig : orig + '.apk'}`;
    const dest = path.join(APK_DIR, file);
    const out = fs.createWriteStream(dest);
    let size = 0, aborted = false;
    req.on('data', (c) => {
      size += c.length;
      if (size > MAX_UPLOAD && !aborted) { aborted = true; req.destroy(); out.destroy(); fs.rm(dest, () => {}); }
    });
    req.pipe(out);
    out.on('finish', () => {
      if (aborted) return;
      log('upload', file, size);
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ path: `/apk/${file}`, size, name: orig }));
    });
    out.on('error', () => { if (!res.headersSent) { res.writeHead(500); res.end('erro'); } });
    return;
  }

  // Painel envia (ou troca) o APK do aplicativo de streaming.
  if (p === '/api/streaming' && req.method === 'POST') {
    if (!authOk(req, url)) { res.writeHead(401); return res.end('unauthorized'); }
    const orig = (url.searchParams.get('name') || 'streaming.apk').replace(/[^\w.\-]+/g, '_').slice(0, 120);
    const tmp = STREAM_APK + '.up';
    const out = fs.createWriteStream(tmp);
    let size = 0, aborted = false;
    req.on('data', (c) => { size += c.length; if (size > MAX_UPLOAD && !aborted) { aborted = true; req.destroy(); out.destroy(); fs.rm(tmp, () => {}); } });
    req.pipe(out);
    out.on('finish', () => {
      if (aborted) return;
      // tem que ser um APK (zip começa com "PK")
      const fd = fs.openSync(tmp, 'r'); const head = Buffer.alloc(2); fs.readSync(fd, head, 0, 2, 0); fs.closeSync(fd);
      if (size < 1000 || head.toString() !== 'PK') { fs.rm(tmp, () => {}); res.writeHead(400); return res.end('isso não é um APK'); }
      fs.renameSync(tmp, STREAM_APK);
      streaming = { name: orig.endsWith('.apk') ? orig : orig + '.apk', size, at: Date.now() };
      fs.writeFileSync(STREAM_META, JSON.stringify(streaming));
      log('apk de streaming trocado', streaming.name, size);
      res.writeHead(200, { 'content-type': 'application/json' }); res.end(JSON.stringify(streaming));
      broadcastDevices();
    });
    out.on('error', () => { if (!res.headersSent) { res.writeHead(500); res.end('erro'); } });
    return;
  }

  // TV baixa o aplicativo de streaming (só TV cadastrada; sem extensão no caminho: a Cloudflare não guarda em cache)
  if (p === '/streaming-app') {
    const dev = (url.searchParams.get('device') || '').slice(0, 64);
    if (!agentOk(req, url) || (!clients[dev] && !authOk(req, url)) || blocked[dev]) { res.writeHead(401); return res.end('unauthorized'); }
    return fs.stat(STREAM_APK, (err, st) => {
      if (err) { res.writeHead(404); return res.end('nenhum aplicativo de streaming no painel'); }
      res.writeHead(200, { 'content-type': MIME['.apk'], 'content-length': st.size, 'cache-control': 'no-store',
        'x-app-name': (streaming && streaming.name) || 'streaming.apk',
        'content-disposition': 'attachment; filename="' + ((streaming && streaming.name) || 'streaming.apk').replace(/"/g, '') + '"' });
      fs.createReadStream(STREAM_APK).pipe(res);
    });
  }

  // Download do APK pelo agente (token na query)
  if (p.startsWith('/apk/')) {
    if (!agentOk(req, url)) { res.writeHead(401); return res.end('unauthorized'); }
    const f = path.join(APK_DIR, path.basename(p));
    return fs.stat(f, (err, st) => {
      if (err) { res.writeHead(404); return res.end('not found'); }
      res.writeHead(200, { 'content-type': MIME['.apk'], 'content-length': st.size });
      fs.createReadStream(f).pipe(res);
    });
  }

  // Arquivo vindo da TV (o agente envia): guarda e avisa os painéis que assistem o aparelho.
  if (p === '/api/fromtv' && req.method === 'POST') {
    if (!agentOk(req, url)) { res.writeHead(401); return res.end('unauthorized'); }
    const deviceId = (url.searchParams.get('device') || '').slice(0, 64);
    const orig = (url.searchParams.get('name') || 'arquivo').replace(/[^\w.\-]+/g, '_').slice(0, 120);
    const file = `${Date.now()}-${crypto.randomBytes(8).toString('hex')}-${orig}`;
    const dest = path.join(FILES_DIR, file);
    const out = fs.createWriteStream(dest);
    let size = 0, aborted = false;
    req.on('data', (c) => { size += c.length; if (size > MAX_UPLOAD && !aborted) { aborted = true; req.destroy(); out.destroy(); fs.rm(dest, () => {}); } });
    req.pipe(out);
    out.on('finish', () => {
      if (aborted) return;
      const a = agents.get(deviceId);
      const msg = JSON.stringify({ type: 'downloadReady', name: orig, url: `/files/${file}`, size });
      if (a) for (const w of a.watchers) if (w.readyState === 1) w.send(msg);
      res.writeHead(200, { 'content-type': 'application/json' }); res.end(JSON.stringify({ ok: true }));
    });
    out.on('error', () => { if (!res.headersSent) { res.writeHead(500); res.end('erro'); } });
    return;
  }

  // Download, pelo painel, de um arquivo que veio da TV.
  if (p.startsWith('/files/')) {
    if (!authOk(req, url)) { res.writeHead(401); return res.end('unauthorized'); }
    const f = path.join(FILES_DIR, path.basename(p));
    return fs.stat(f, (err, st) => {
      if (err) { res.writeHead(404); return res.end('not found'); }
      const name = path.basename(p).replace(/^\d+-[0-9a-f]+-/, '');
      res.writeHead(200, { 'content-type': 'application/octet-stream', 'content-length': st.size,
        'content-disposition': 'attachment; filename="' + name.replace(/"/g, '') + '"' });
      fs.createReadStream(f).pipe(res);
    });
  }

  if (p === '/api/setup') {
    if (req.method === 'GET') { res.writeHead(200, { 'content-type': 'application/json' }); return res.end(JSON.stringify({ needsSetup: !adminHash })); }
    if (req.method === 'POST') {
      if (adminHash) { res.writeHead(403); return res.end('já configurado'); }
      let body = '';
      req.on('data', (c) => { body += c; if (body.length > 1000) req.destroy(); });
      req.on('end', () => {
        let pw = ''; try { pw = JSON.parse(body).password || ''; } catch {}
        if (pw.length < 8) { res.writeHead(400); return res.end('senha curta (mín. 8)'); }
        adminHash = sha(pw);
        fs.writeFileSync(ADMIN_FILE, JSON.stringify({ hash: adminHash, created: new Date().toISOString() }));
        log('senha do painel criada');
        res.writeHead(200, { 'content-type': 'application/json' }); res.end('{"ok":true}');
      });
      return;
    }
  }

  // Link curto para baixar o app na TV (sem extensão: a Cloudflare não guarda em cache)
  if (p === '/app' || p === '/tv' || p === '/baixar') {
    const f = path.join(__dirname, 'public', 'agent.apk');
    return fs.stat(f, (err, st) => {
      if (err) { res.writeHead(404); return res.end('not found'); }
      res.writeHead(200, { 'content-type': MIME['.apk'], 'content-length': st.size, 'cache-control': 'no-store',
        'content-disposition': 'attachment; filename="TechSolutions.apk"' });
      fs.createReadStream(f).pipe(res);
    });
  }

  if (p === '/api/devices') {
    if (!authOk(req, url)) { res.writeHead(401); return res.end('unauthorized'); }
    res.writeHead(200, { 'content-type': 'application/json' });
    return res.end(JSON.stringify(deviceList()));
  }

  // Arquivos estáticos do painel
  const rel = p === '/' ? 'index.html' : p.slice(1);
  const f = path.join(__dirname, 'public', path.normalize(rel).replace(/^(\.\.[/\\])+/, ''));
  fs.readFile(f, (err, buf) => {
    if (err) { res.writeHead(404); return res.end('not found'); }
    // sem cache (Cloudflare guardava o agent.apk antigo)
    res.writeHead(200, { 'content-type': MIME[path.extname(f)] || 'application/octet-stream', 'cache-control': 'no-store, max-age=0' });
    res.end(buf);
  });
});

// ---------- WebSocket ----------
const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 8 * 1024 * 1024 });

wss.on('connection', (ws, req) => {
  const url = new URL(req.url, 'http://x');
  const role = url.searchParams.get('role');
  if (!(role === 'agent' ? agentOk(req, url) : authOk(req, url))) { ws.close(4001, 'unauthorized'); return; }
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });

  if (role === 'agent') {
    const id = (url.searchParams.get('id') || '').slice(0, 64);
    if (!id) return ws.close(4002, 'id requerido');
    if (blocked[id]) return ws.close(4003, 'apagado pelo suporte');
    const old = agents.get(id);
    // painéis que estavam olhando esta TV continuam olhando quando ela reconecta (atualização do app, queda de internet)
    const watchers = old ? old.watchers : new Set();
    for (const p of panels) if (p.watching === id && p.readyState === 1) watchers.add(p);
    if (old && old.ws !== ws) try { old.ws.terminate(); } catch {}
    const a = { ws, info: { name: url.searchParams.get('name') || id, online: true, since: Date.now(), ip: req.headers['x-forwarded-for'] || req.socket.remoteAddress }, watchers };
    agents.set(id, a);
    // TV sem cadastro só recebe número depois da 1ª info (pode ser cliente antigo trazendo o número de volta).
    // "assigned" apaga o nome guardado na TV: nunca mandar enquanto o cadastro está pending.
    const c = clients[id];
    if (c) { c.lastSeen = Date.now(); saveClients(); if (!c.pending) sendJson(ws, { type: 'assigned', num: c.num, client: c.name || '' }); }
    log('agent on', id, a.info.name, 'cliente nº', c ? c.num : '(aguardando info)');
    broadcastDevices();
    updateStream(id);

    a.lastMsg = Date.now();
    ws.on('message', (data, isBinary) => {
      a.lastMsg = Date.now();
      if (isBinary) {
        // Frame JPEG -> todos os painéis assistindo (com backpressure simples)
        for (const p of a.watchers) if (!p.paused && p.readyState === 1 && p.bufferedAmount < 2 * 1024 * 1024) p.send(data, { binary: true });
        return;
      }
      let m; try { m = JSON.parse(data); } catch { return; }
      if (m.type === 'hb') { a.hb = true; return; } // "estou viva" (app 2.0+)
      if (m.type === 'info') {
        Object.assign(a.info, m.info || {});
        const fresh = !clients[id];
        const c = clientFor(id, a.info); c.lastSeen = Date.now();
        if (restoreFrom(id, a.info) || (fresh && !c.pending)) sendJson(ws, { type: 'assigned', num: c.num, client: c.name || '' });
        for (const k of ['model', 'android', 'agentVersion']) if (a.info[k]) c[k] = a.info[k];
        // VPN: a TV diz qual config está usando; se não for a certa (IP do servidor mudou, apps trocados), manda de novo
        if ((a.info.build || 0) >= 31 && !c.pending) {
          const want = vpn.cmdFor(id);
          if ((a.info.vpnHash || '') !== want.hash) sendJson(ws, want);
        }
        // 1ª info com versão depois de conectar: espera 3 s a TV assentar e roda a manutenção do dia
        if (!a.autoArmed && a.info.build) { a.autoArmed = true; setTimeout(() => autoRun(id, a), 3000); }
        saveClients(); broadcastDevices(); return;
      }
      if (m.type === 'status' && a.ppDone && m.level !== 'info' && /^Play Protect:/.test(m.msg || '')) a.ppDone();
      // status, apps, screen, etc. -> painéis que assistem (ou todos se for status)
      const out = JSON.stringify({ ...m, device: id });
      const targets = m.type === 'status' ? panels : a.watchers;
      for (const p of targets) if (p.readyState === 1) p.send(out);
    });
    ws.on('close', () => {
      if (agents.get(id) === a) { agents.delete(id); if (clients[id]) { clients[id].lastSeen = Date.now(); saveClients(); } log('agent off', id); broadcastDevices(); }
    });
    return;
  }

  // painel
  panels.add(ws);
  ws.watching = null; ws.paused = false;
  sendJson(ws, { type: 'devices', list: deviceList(), streaming, blocked: blockedList(), vpn: vpn.serverInfo(), appBuild: APP_BUILD, autoOn: auto.on });
  ws.on('message', (data) => {
    let m; try { m = JSON.parse(data); } catch { return; }
    if (m.type === 'watch') {
      if (ws.watching && agents.get(ws.watching)) { agents.get(ws.watching).watchers.delete(ws); updateStream(ws.watching); }
      ws.watching = m.id || null; ws.paused = !!m.paused; // painel entra sem imagem; só liga ao clicar em Ver tela
      const a = ws.watching && agents.get(ws.watching);
      if (a) { a.watchers.add(ws); updateStream(ws.watching); sendJson(a.ws, { type: 'hello' }); }
      broadcastDevices();
    } else if (m.type === 'pause') {
      // pausa só a imagem: a TV continua conectada, com a permissão, e o controle funciona
      ws.paused = !!m.on;
      if (ws.watching) updateStream(ws.watching);
    } else if (m.type === 'setClient') {
      // nome / observação do cliente (dados do painel)
      const c = clients[m.id]; if (!c) return;
      if (typeof m.name === 'string') c.name = m.name.slice(0, 80).trim();
      if (typeof m.notes === 'string') c.notes = m.notes.slice(0, 500);
      // palavra secreta: aparelho some da lista e só aparece digitando a palavra na busca ('' = visível)
      if (typeof m.secret === 'string') { const w = m.secret.trim().toLowerCase().slice(0, 60); if (w) c.hideHash = sha('tvr-hide:' + w); else delete c.hideHash; }
      saveClients(); broadcastDevices();
      // pending: não manda agora, senão um nome vazio apagaria o que a TV guardou
      const a = agents.get(m.id); if (a && (!c.pending || c.name)) sendJson(a.ws, { type: 'assigned', num: c.num, client: c.name });
    } else if (m.type === 'deleteClient') {
      // apaga o cliente da lista e bloqueia a TV (senão ela volta sozinha com número novo)
      const c = clients[m.id] || {};
      blocked[m.id] = { num: c.num, name: c.name || '', model: c.model || '', at: Date.now() };
      delete clients[m.id]; saveClients(); saveBlocked(); vpn.forget(m.id);
      const a = agents.get(m.id);
      if (a) { agents.delete(m.id); try { a.ws.close(4003, 'apagado pelo suporte'); } catch {} setTimeout(() => { try { a.ws.terminate(); } catch {} }, 3000); }
      log('cliente apagado', m.id, c.num);
      broadcastDevices();
      sendJson(ws, { type: 'status', level: 'ok', msg: `Cliente nº ${String(c.num || '').padStart(4, '0')} apagado` });
    } else if (m.type === 'vpnSet') {
      const ids = Array.isArray(m.ids) ? m.ids : [m.id];
      let ok = 0, err = '';
      for (const id of ids) {
        if (!clients[id]) continue;
        const r = vpn.set(id, !!m.on, Array.isArray(m.apps) ? m.apps : undefined);
        if (r.error) { err = r.error; continue; }
        ok++;
        const a = agents.get(id);
        if (a && (a.info.build || 0) >= 31) sendJson(a.ws, r.cmd);
      }
      broadcastDevices();
      if (err) sendJson(ws, { type: 'status', level: 'error', msg: 'VPN: ' + err });
      else sendJson(ws, { type: 'status', level: 'ok', msg: `VPN ${m.on ? 'ligada' : 'desligada'}` + (ids.length > 1 ? ` em ${ok} TV(s)` : '') + (m.on ? ' (a TV testa e avisa)' : '') });
    } else if (m.type === 'autoSet') {
      auto.on = !!m.on; saveAuto(); broadcastDevices();
      sendJson(ws, { type: 'status', level: 'ok', msg: 'Atualização automática ' + (auto.on ? 'ligada' : 'desligada') });
    } else if (m.type === 'unblockClient') {
      if (blocked[m.id]) { delete blocked[m.id]; saveBlocked(); broadcastDevices(); sendJson(ws, { type: 'status', level: 'ok', msg: 'TV desbloqueada: quando ela ligar, volta para a lista com número novo' }); }
    } else if (m.type === 'forgetClient') {
      if (agents.get(m.id)) return sendJson(ws, { type: 'status', level: 'error', msg: 'Só dá para remover cliente offline' });
      delete clients[m.id]; saveClients(); broadcastDevices();
    } else if (m.type === 'cmd') {
      const a = agents.get(m.id || ws.watching);
      if (!a) return sendJson(ws, { type: 'status', level: 'error', msg: 'Dispositivo offline' });
      sendJson(a.ws, m.cmd);
    }
  });
  ws.on('close', () => {
    panels.delete(ws);
    const a = ws.watching && agents.get(ws.watching);
    if (a) { a.watchers.delete(ws); updateStream(ws.watching); broadcastDevices(); }
  });
});

// keepalive (derruba conexões mortas atrás de NAT)
setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; }
    ws.isAlive = false; try { ws.ping(); } catch {}
  }
}, 15000);
// TV que manda "estou viva" (a cada 15 s) e parou: offline em até ~35 s (tirada da tomada, caiu a internet)
setInterval(() => {
  const now = Date.now();
  for (const [id, a] of agents) if (a.hb && now - a.lastMsg > 33000) { log('agent sem sinal', id); try { a.ws.terminate(); } catch {} }
}, 5000);

// painel: atualiza o estado do servidor VPN (online/offline) sem esperar outra mudança
let vpnWasOnline = null;
function vpnTick() { const on = vpn.serverInfo().online; if (on !== vpnWasOnline) { vpnWasOnline = on; broadcastDevices(); } }
setInterval(vpnTick, 30000);
let vpnStatsAt = 0;
setInterval(() => { if (Date.now() - vpnStatsAt > 60000 && panels.size) { vpnStatsAt = Date.now(); broadcastDevices(); } }, 60000);

// limpeza de APKs antigos
setInterval(() => {
  fs.readdir(APK_DIR, (e, files) => {
    if (e) return;
    for (const f of files) {
      const fp = path.join(APK_DIR, f);
      fs.stat(fp, (er, st) => { if (!er && Date.now() - st.mtimeMs > APK_TTL_H * 3600e3) fs.rm(fp, () => {}); });
    }
  });
}, 3600e3);

server.listen(PORT, () => log(`TV Remote relay em http://0.0.0.0:${PORT}`));
