// VPN por app (WireGuard): o servidor de casa (container tv-vpn) puxa daqui a lista de TVs liberadas,
// e cada TV recebe uma config WireGuard só com os apps escolhidos no painel (o resto da TV sai pela internet normal).
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const NET = '10.77.0.'; // .1 = servidor, .2+ = TVs

function b64(u) { return Buffer.from(u, 'base64url').toString('base64'); }
function keyPair() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('x25519');
  return { priv: b64(privateKey.export({ format: 'jwk' }).d), pub: b64(publicKey.export({ format: 'jwk' }).x) };
}
const isKey = (k) => typeof k === 'string' && /^[A-Za-z0-9+/]{42}[AEIMQUYcgkosw480]=$/.test(k);
const cleanPkg = (p) => String(p || '').trim().replace(/[^\w.]/g, '').slice(0, 150);

module.exports = function createVpn({ DATA_DIR, log }) {
  const FILE = path.join(DATA_DIR, 'vpn.json');
  let st = { secret: '', server: {}, peers: {} };
  try { st = Object.assign(st, JSON.parse(fs.readFileSync(FILE, 'utf8'))); } catch {}
  if (!st.secret) { st.secret = crypto.randomBytes(24).toString('base64url'); save(); }
  const SECRET = process.env.VPN_SECRET || st.secret;
  let stats = {}; // pub -> { hs, rx, tx, ep }

  function save() {
    fs.writeFile(FILE + '.tmp', JSON.stringify(st, null, 1), (e) => { if (!e) fs.rename(FILE + '.tmp', FILE, () => {}); });
  }
  function nextAddr() {
    const used = new Set(Object.values(st.peers).map((p) => p.addr));
    for (let i = 2; i < 255; i++) if (!used.has(NET + i)) return NET + i;
    return null;
  }
  function peerFor(id) {
    if (!st.peers[id]) {
      const addr = nextAddr(); if (!addr) return null;
      st.peers[id] = { ...keyPair(), addr, on: false, apps: [] };
      save();
    }
    return st.peers[id];
  }
  function endpoint() {
    const host = process.env.VPN_HOST || st.server.ip;
    const port = parseInt(process.env.VPN_PORT || st.server.port || 51820, 10);
    return host ? (host.includes(':') && !host.startsWith('[') ? `[${host}]` : host) + ':' + port : '';
  }
  const serverReady = () => isKey(st.server.pub) && !!endpoint();
  const serverOnline = () => !!st.server.seen && Date.now() - st.server.seen < 90e3;

  function confFor(id) {
    const p = st.peers[id];
    if (!p || !p.on || !p.apps.length || !serverReady()) return '';
    return [
      '[Interface]', `PrivateKey = ${p.priv}`, `Address = ${p.addr}/32`, `DNS = ${process.env.VPN_DNS || '1.1.1.1, 8.8.8.8'}`,
      'MTU = 1280', `IncludedApplications = ${p.apps.join(', ')}`, '',
      '[Peer]', `PublicKey = ${st.server.pub}`, 'AllowedIPs = 0.0.0.0/0', `Endpoint = ${endpoint()}`, 'PersistentKeepalive = 25', '',
    ].join('\n');
  }
  const hashOf = (s) => crypto.createHash('sha1').update(s).digest('hex').slice(0, 16);
  /** Comando que a TV recebe (conf vazia = desligar). */
  function cmdFor(id) { const conf = confFor(id); return { type: 'vpn', on: !!conf, conf, hash: conf ? hashOf(conf) : '' }; }

  /** Painel: liga/desliga e escolhe os apps de uma TV. */
  function set(id, on, apps) {
    const p = peerFor(id); if (!p) return { error: 'Limite de 253 TVs na VPN' };
    if (Array.isArray(apps)) p.apps = [...new Set(apps.map(cleanPkg).filter(Boolean))].slice(0, 30);
    p.on = !!on && p.apps.length > 0;
    save();
    if (on && !p.apps.length) return { error: 'Escolha pelo menos um aplicativo' };
    if (on && !serverReady()) return { error: 'O servidor VPN (tv-vpn) ainda não conectou. Veja a caixa VPN no painel.' };
    return { cmd: cmdFor(id) };
  }

  /** Dados da TV para a lista do painel. */
  function infoFor(id) {
    const p = st.peers[id]; if (!p) return {};
    const s = stats[p.pub] || {};
    return { vpnOn: !!p.on, vpnApps: p.apps, vpnAddr: p.addr, vpnSrvHs: s.hs || 0, vpnSrvRx: s.rx || 0, vpnSrvTx: s.tx || 0 };
  }
  function serverInfo() {
    return { ready: serverReady(), online: serverOnline(), endpoint: endpoint(), seen: st.server.seen || 0, secret: SECRET,
      host: process.env.VPN_HOST || '', tvs: Object.values(st.peers).filter((p) => p.on).length };
  }

  /**
   * Sincronização com o container tv-vpn: ele manda a chave pública dele, IP público e `wg show wg0 dump`,
   * e recebe as TVs liberadas ("CHAVE_PUBLICA IP" por linha). Devolve true se o endpoint mudou.
   */
  function sync(q, body) {
    const before = endpoint() + '|' + st.server.pub;
    if (isKey(q.pub)) st.server.pub = q.pub;
    if (q.ip && /^[0-9a-fA-F.:]{3,45}$/.test(q.ip)) st.server.ip = q.ip;
    if (q.port && /^\d{2,5}$/.test(q.port)) st.server.port = parseInt(q.port, 10);
    st.server.seen = Date.now();
    const s = {};
    for (const line of String(body || '').split('\n')) {
      const f = line.split('\t'); // pub psk endpoint allowed-ips handshake rx tx keepalive
      if (f.length >= 8 && isKey(f[0])) s[f[0]] = { ep: f[2], hs: parseInt(f[4], 10) * 1000 || 0, rx: +f[5] || 0, tx: +f[6] || 0 };
    }
    stats = s;
    const changed = before !== endpoint() + '|' + st.server.pub;
    if (changed) { save(); log('vpn: servidor', endpoint(), st.server.pub); }
    const peers = Object.values(st.peers).filter((p) => p.on).map((p) => `${p.pub} ${p.addr}`).join('\n');
    return { text: peers + (peers ? '\n' : ''), changed };
  }
  const secretOk = (s) => { const a = Buffer.from(String(s || '')), b = Buffer.from(SECRET); return a.length === b.length && crypto.timingSafeEqual(a, b); };
  function forget(id) { if (st.peers[id]) { delete st.peers[id]; save(); } }

  return { set, cmdFor, infoFor, serverInfo, sync, secretOk, forget, hashOf, has: (id) => !!(st.peers[id] && st.peers[id].on), known: (id) => !!st.peers[id] };
};
