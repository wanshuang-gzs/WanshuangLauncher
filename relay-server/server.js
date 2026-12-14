#!/usr/bin/env node
'use strict';

/**
 * 晚霜联机中继服务器
 * - 6666 端口：网页管理后台 + 绑定/状态 API
 * - 6667 端口：游戏流量中继（TCP）
 *
 * 仅依赖 Node.js 18+ 内置模块，无需 npm install。
 */

const http = require('http');
const https = require('https');
const net = require('net');
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');

const VERSION = '1.0.0';
const HTTP_PORT = parseInt(process.env.WSL_RELAY_HTTP_PORT || '6666', 10);
const RELAY_PORT = parseInt(process.env.WSL_RELAY_TCP_PORT || '6667', 10);
const DATA_DIR = process.env.WSL_RELAY_DATA || (process.platform === 'win32'
  ? path.join(process.env.PROGRAMDATA || path.join(os.homedir(), 'AppData', 'Local'), 'WanshuangRelay', 'data')
  : '/opt/wanshuang-relay/data');
const CONFIG_FILE = path.join(DATA_DIR, 'config.json');
const LOG_FILE = path.join(DATA_DIR, 'relay.log');

fs.mkdirSync(DATA_DIR, { recursive: true });

function log(...args) {
  const line = '[' + new Date().toISOString() + '] ' + args.map(a => (typeof a === 'string' ? a : JSON.stringify(a))).join(' ');
  console.log(line);
  try { fs.appendFileSync(LOG_FILE, line + '\n'); } catch {}
}

// ── 工具 ──
const ID_CHARS = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
function randomChars(n) {
  let s = '';
  const b = crypto.randomBytes(n);
  for (let i = 0; i < n; i++) s += ID_CHARS[b[i] % ID_CHARS.length];
  return s;
}
const makeServerId = () => randomChars(12);
const makeTempPassword = () => randomChars(10);
function makeRoomCode() {
  const r = randomChars(8);
  return r.slice(0, 4) + '-' + r.slice(4);
}
const makeToken = () => crypto.randomBytes(24).toString('hex');
const isValidPhone = (p) => /^1[3-9]\d{9}$/.test(String(p || '').trim());

// ── 配置 ──
function defaultConfig() {
  return {
    serverId: makeServerId(),
    serverName: '我的联机服务器',
    tempPassword: makeTempPassword(),
    adminPhone: '',
    smsService: {
      baseUrl: process.env.WSL_SMS_URL || 'http://43.108.54.93:6666',
      apiKey: process.env.WSL_SMS_API_KEY || '',
    },
    bindings: [],
    invites: [],
    createdAt: Date.now(),
  };
}

function loadConfig() {
  const def = defaultConfig();
  try {
    const c = JSON.parse(fs.readFileSync(CONFIG_FILE, 'utf8'));
    return {
      ...def,
      ...c,
      smsService: {
        baseUrl: (c.smsService && c.smsService.baseUrl) || def.smsService.baseUrl,
        apiKey: (c.smsService && c.smsService.apiKey) || def.smsService.apiKey,
      },
      bindings: Array.isArray(c.bindings) ? c.bindings : [],
      invites: Array.isArray(c.invites) ? c.invites : [],
    };
  } catch {
    return def;
  }
}

function saveConfig() {
  try {
    fs.writeFileSync(CONFIG_FILE, JSON.stringify(config, null, 2));
    try { fs.chmodSync(CONFIG_FILE, 0o600); } catch {}
  } catch (e) {
    log('保存配置失败:', e.message);
  }
}

let config = loadConfig();
saveConfig();

if (process.argv.includes('--reset-password')) {
  config.tempPassword = makeTempPassword();
  saveConfig();
  console.log('新的临时密码: ' + config.tempPassword);
  process.exit(0);
}

// ── 会话 ──
const sessions = new Map(); // token -> { expires }
function createSession() {
  const token = makeToken();
  sessions.set(token, { expires: Date.now() + 12 * 3600 * 1000 });
  return token;
}
function checkSession(req) {
  const auth = String(req.headers.authorization || '');
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : '';
  const s = sessions.get(token);
  if (!s) return null;
  if (s.expires < Date.now()) { sessions.delete(token); return null; }
  s.expires = Date.now() + 12 * 3600 * 1000;
  return token;
}

// ── 短信验证码 ──
const SMS_CODE_TTL = 5 * 60 * 1000;
const smsCodes = new Map(); // phone -> { code, expires, scene, lastSent, attempts }

function smsConfigured() {
  const s = config.smsService || {};
  return !!(s.baseUrl && s.apiKey);
}

function accountConfigured() {
  return !!(config.smsService && config.smsService.baseUrl);
}

function callSmsService(pathname, payload) {
  return new Promise((resolve, reject) => {
    const base = String(config.smsService.baseUrl || '').replace(/\/+$/, '');
    if (!base) return reject(new Error('未配置短信服务地址'));
    const target = new URL(base + pathname);
    const body = Buffer.from(JSON.stringify(payload));
    const transport = target.protocol === 'https:' ? https : http;
    const req = transport.request({
      hostname: target.hostname,
      port: target.port || (target.protocol === 'https:' ? 443 : 80),
      path: target.pathname + target.search,
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Content-Length': body.length,
        'X-Api-Key': config.smsService.apiKey,
      },
      timeout: 12000,
    }, res => {
      let d = '';
      res.on('data', c => (d += c));
      res.on('end', () => {
        let j;
        try { j = JSON.parse(d); } catch { return reject(new Error('短信服务返回异常')); }
        if (res.statusCode >= 200 && res.statusCode < 300 && j.ok) return resolve(j);
        const err = new Error(j.error || ('短信服务错误 HTTP ' + res.statusCode));
        err.status = res.statusCode;
        reject(err);
      });
    });
    req.on('timeout', () => req.destroy(new Error('短信服务超时')));
    req.on('error', e => reject(new Error('短信服务网络错误: ' + e.message)));
    req.write(body);
    req.end();
  });
}

async function sendSmsCode(phone, scene) {
  const prev = smsCodes.get(phone);
  if (prev && Date.now() - prev.lastSent < 60 * 1000) {
    throw new Error('发送过于频繁，请 ' + Math.ceil((60 * 1000 - (Date.now() - prev.lastSent)) / 1000) + ' 秒后再试');
  }
  smsCodes.set(phone, { scene, lastSent: Date.now() });

  if (smsConfigured()) {
    try {
      await callSmsService('/api/sms/send', { phone });
    } catch (e) {
      smsCodes.delete(phone);
      throw e;
    }
    log('已通过短信认证服务发送验证码到 ' + phone.slice(0, 3) + '****' + phone.slice(7));
    return { devMode: false };
  }

  const code = String(crypto.randomInt(100000, 1000000));
  smsCodes.set(phone, { code, expires: Date.now() + SMS_CODE_TTL, scene, lastSent: Date.now(), attempts: 0 });
  log('【开发模式】' + phone + ' 的验证码: ' + code + '（未配置短信认证服务，验证码只输出到服务器终端）');
  return { devMode: true };
}

async function verifySmsCode(phone, code, scene) {
  if (smsConfigured()) {
    const r = await callSmsService('/api/sms/verify', { phone, code: String(code || '').trim() });
    if (!r.verified) throw new Error('验证码错误或已过期');
    return;
  }
  const rec = smsCodes.get(phone);
  if (!rec || !rec.code) throw new Error('请先获取验证码');
  if (rec.expires < Date.now()) { smsCodes.delete(phone); throw new Error('验证码已过期，请重新获取'); }
  if (scene && rec.scene !== scene) throw new Error('验证码场景不匹配，请重新获取');
  rec.attempts = (rec.attempts || 0) + 1;
  if (rec.attempts > 6) { smsCodes.delete(phone); throw new Error('尝试次数过多，请重新获取验证码'); }
  if (String(code).trim() !== rec.code) throw new Error('验证码错误');
  smsCodes.delete(phone);
}

function postAccountService(pathname, body) {
  return new Promise((resolve, reject) => {
    const base = String(config.smsService.baseUrl || '').replace(/\/+$/, '');
    if (!base) return reject(new Error('未配置账号服务地址'));
    const target = new URL(base + pathname);
    const data = Buffer.from(JSON.stringify(body || {}));
    const transport = target.protocol === 'https:' ? https : http;
    const req = transport.request({
      hostname: target.hostname,
      port: target.port || (target.protocol === 'https:' ? 443 : 80),
      path: target.pathname + target.search,
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Content-Length': data.length },
      timeout: 15000,
    }, res => {
      let d = '';
      res.on('data', c => (d += c));
      res.on('end', () => {
        let json;
        try { json = JSON.parse(d); } catch { return reject(new Error('账号服务返回异常')); }
        if (res.statusCode >= 200 && res.statusCode < 300) return resolve(json);
        const err = new Error(json.error || ('账号服务错误 HTTP ' + res.statusCode));
        err.status = res.statusCode;
        reject(err);
      });
    });
    req.on('timeout', () => req.destroy(new Error('账号服务超时')));
    req.on('error', e => reject(new Error('账号服务网络错误: ' + e.message)));
    req.write(data);
    req.end();
  });
}

function fetchAccount(token) {
  return new Promise((resolve, reject) => {
    const base = String(config.smsService.baseUrl || '').replace(/\/+$/, '');
    if (!base) return reject(new Error('未配置账号服务地址'));
    const target = new URL(base + '/api/auth/me');
    const transport = target.protocol === 'https:' ? https : http;
    const req = transport.request({
      hostname: target.hostname,
      port: target.port || (target.protocol === 'https:' ? 443 : 80),
      path: target.pathname + target.search,
      method: 'GET',
      headers: { Authorization: 'Bearer ' + token },
      timeout: 12000,
    }, res => {
      let data = '';
      res.on('data', chunk => (data += chunk));
      res.on('end', () => {
        let json;
        try { json = JSON.parse(data); } catch { return reject(new Error('账号服务返回异常')); }
        if (res.statusCode === 401) {
          const err = new Error('登录已过期，请重新登录');
          err.status = 401;
          return reject(err);
        }
        if (res.statusCode >= 200 && res.statusCode < 300 && json.ok && json.account) {
          return resolve(json.account);
        }
        reject(new Error(json.error || ('账号服务错误 HTTP ' + res.statusCode)));
      });
    });
    req.on('timeout', () => req.destroy(new Error('账号服务超时')));
    req.on('error', e => reject(new Error('账号服务网络错误: ' + e.message)));
    req.end();
  });
}

// ── 中继 ──
const FRAME_DATA = 0;
const FRAME_OPEN = 1;
const FRAME_CLOSE = 2;

const rooms = new Map(); // code -> { code, host, phone, guests: Map<stream, socket>, createdAt }
let nextStream = 1;

function relayStats() {
  let roomsCount = 0;
  let users = 0;
  for (const r of rooms.values()) {
    if (r.host && !r.host.destroyed) {
      roomsCount++;
      users += 1 + r.guests.size;
    }
  }
  return { rooms: roomsCount, users };
}

function sendJsonFrame(socket, obj) {
  try { socket.write(JSON.stringify(obj) + '\n'); } catch {}
}

function sendFrame(socket, type, stream, payload) {
  if (!socket || socket.destroyed) return;
  const body = payload || Buffer.alloc(0);
  const head = Buffer.allocUnsafe(9);
  head[0] = type;
  head.writeUInt32BE(stream >>> 0, 1);
  head.writeUInt32BE(body.length, 5);
  try { socket.write(Buffer.concat([head, body])); } catch {}
}

function attachFrames(socket, initial, onFrame, onClose) {
  let buf = initial && initial.length ? Buffer.from(initial) : Buffer.alloc(0);
  let closed = false;
  const processBuf = () => {
    while (buf.length >= 9) {
      const type = buf[0];
      const stream = buf.readUInt32BE(1);
      const len = buf.readUInt32BE(5);
      if (len > 8 * 1024 * 1024) { socket.destroy(); return; }
      if (buf.length < 9 + len) return;
      const payload = buf.subarray(9, 9 + len);
      buf = buf.subarray(9 + len);
      try { onFrame(type, stream, payload); } catch (e) { log('中继帧处理异常:', e.message); }
    }
  };
  const onData = (chunk) => {
    const next = buf.length ? Buffer.concat([buf, chunk]) : chunk;
    buf = next;
    processBuf();
  };
  socket.on('data', onData);
  socket.on('close', () => {
    if (closed) return;
    closed = true;
    try { onClose(); } catch {}
  });
  processBuf();
}

function authenticateRelay(msg) {
  if (!msg || String(msg.serverId || '') !== config.serverId) return null;
  const phone = String(msg.phone || '');
  const token = String(msg.token || '');
  return config.bindings.find(b => b.token === token && b.phone === phone) || null;
}

function handleRelay(socket) {
  socket.setNoDelay(true);
  socket.setKeepAlive(true, 30000);
  let buf = Buffer.alloc(0);
  let done = false;

  const onData = (chunk) => {
    if (done) return;
    buf = Buffer.concat([buf, chunk]);
    if (buf.length > 64 * 1024) { socket.destroy(); return; }
    const idx = buf.indexOf(10);
    if (idx === -1) return;
    const line = buf.subarray(0, idx).toString('utf8');
    const rest = buf.subarray(idx + 1);
    done = true;
    socket.removeListener('data', onData);

    let msg;
    try { msg = JSON.parse(line); } catch { socket.destroy(); return; }
    const binding = authenticateRelay(msg);
    if (!binding) {
      sendJsonFrame(socket, { t: 'error', error: '绑定信息无效，请重新在启动器中添加该服务器' });
      socket.end();
      return;
    }

    if (msg.t === 'host') hostRelay(socket, rest, binding, msg);
    else if (msg.t === 'join') guestRelay(socket, rest, binding, msg);
    else {
      sendJsonFrame(socket, { t: 'error', error: '未知的请求类型' });
      socket.end();
    }
  };

  socket.on('data', onData);
  socket.on('error', () => {});
  socket.on('close', () => {});
}

function hostRelay(socket, rest, binding, msg) {
  // 同一手机号旧房间自动关闭
  for (const [code, room] of rooms) {
    if (room.host === socket) continue;
    if (room.phone === binding.phone) {
      try { room.host.destroy(); } catch {}
      rooms.delete(code);
    }
  }

  let code = makeRoomCode();
  while (rooms.has(code)) code = makeRoomCode();
  const room = { code, host: socket, phone: binding.phone, guests: new Map(), createdAt: Date.now() };
  rooms.set(code, room);
  log('房间已创建: ' + code + ' 房主: ' + binding.phone);
  sendJsonFrame(socket, { t: 'host-ok', room: code, relayPort: RELAY_PORT, serverId: config.serverId });

  attachFrames(socket, rest, (type, stream, payload) => {
    if (type === FRAME_DATA) {
      const guest = room.guests.get(stream);
      if (guest) sendFrame(guest, FRAME_DATA, 0, payload);
    } else if (type === FRAME_CLOSE) {
      const guest = room.guests.get(stream);
      if (guest) {
        try { guest.end(); } catch {}
        room.guests.delete(stream);
      }
    }
  }, () => {
    log('房间已关闭: ' + code);
    for (const guest of room.guests.values()) {
      try { guest.end(); } catch {}
    }
    room.guests.clear();
    rooms.delete(code);
  });
}

function guestRelay(socket, rest, binding, msg) {
  const room = rooms.get(String(msg.room || '').trim().toUpperCase());
  if (!room || !room.host || room.host.destroyed) {
    sendJsonFrame(socket, { t: 'error', error: '房间不存在或房主已离线' });
    socket.end();
    return;
  }
  const stream = nextStream++;
  room.guests.set(stream, socket);
  log('玩家加入房间: ' + room.code + ' stream=' + stream);
  sendFrame(room.host, FRAME_OPEN, stream);
  sendJsonFrame(socket, { t: 'join-ok', stream, room: room.code, relayPort: RELAY_PORT });

  attachFrames(socket, rest, (type, sid, payload) => {
    if (type === FRAME_DATA) {
      sendFrame(room.host, FRAME_DATA, stream, payload);
    } else if (type === FRAME_OPEN) {
      sendFrame(room.host, FRAME_OPEN, stream);
    } else if (type === FRAME_CLOSE) {
      sendFrame(room.host, FRAME_CLOSE, stream);
    }
  }, () => {
    room.guests.delete(stream);
    sendFrame(room.host, FRAME_CLOSE, stream);
    log('玩家离开房间: ' + room.code + ' stream=' + stream);
  });
}

const relayServer = net.createServer(handleRelay);

// ── HTTP API ──
function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    let d = '';
    req.on('data', c => {
      d += c;
      if (d.length > 128 * 1024) { reject(new Error('请求体过大')); req.destroy(); }
    });
    req.on('end', () => {
      if (!d) return resolve({});
      try { resolve(JSON.parse(d)); } catch { reject(new Error('请求格式错误')); }
    });
    req.on('error', reject);
  });
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end(body);
}

function maskPhone(p) {
  const s = String(p || '');
  return s.length === 11 ? s.slice(0, 3) + '****' + s.slice(7) : s;
}

function publicStatus() {
  const st = relayStats();
  return {
    ok: true,
    serverId: config.serverId,
    serverName: config.serverName,
    users: st.users,
    rooms: st.rooms,
    relayPort: RELAY_PORT,
    version: VERSION,
  };
}

function adminStatus() {
  return {
    ok: true,
    serverId: config.serverId,
    serverName: config.serverName,
    adminPhone: config.adminPhone,
    smsConfigured: smsConfigured(),
    accountConfigured: accountConfigured(),
    smsBaseUrl: config.smsService.baseUrl,
    users: relayStats().users,
    rooms: relayStats().rooms,
    relayPort: RELAY_PORT,
    httpPort: HTTP_PORT,
    version: VERSION,
    bindings: config.bindings.map(b => ({ phone: b.phone, role: b.role, createdAt: b.createdAt })),
    invites: config.invites.map(i => ({ phone: i.phone, createdAt: i.createdAt })),
  };
}

function phoneAllowed(phone) {
  if (!isValidPhone(phone)) return false;
  if (config.adminPhone === phone) return true;
  if (config.invites.some(i => i.phone === phone)) return true;
  if (config.bindings.some(b => b.phone === phone)) return true;
  return false;
}

function ensureBinding(phone, device) {
  let binding = config.bindings.find(b => b.phone === phone);
  if (!binding) {
    binding = {
      phone,
      token: makeToken(),
      role: phone === config.adminPhone ? 'admin' : 'member',
      createdAt: Date.now(),
      device: String(device || '').slice(0, 100),
    };
    config.bindings.push(binding);
    config.invites = config.invites.filter(i => i.phone !== phone);
    saveConfig();
    log('新设备绑定成功: ' + maskPhone(phone));
  }
  return binding;
}

async function handleApi(req, res, pathname) {
  // 登录
  if (pathname === '/api/login' && req.method === 'POST') {
    const body = await readJsonBody(req);
    if (String(body.password || '') !== config.tempPassword) {
      return sendJson(res, 401, { ok: false, error: '临时密码错误' });
    }
    return sendJson(res, 200, { ok: true, token: createSession() });
  }

  if (pathname === '/api/logout' && req.method === 'POST') {
    const t = checkSession(req);
    if (t) sessions.delete(t);
    return sendJson(res, 200, { ok: true });
  }

  // 公开接口
  if (pathname === '/api/public/status') {
    let qid = '';
    try { qid = new URL(req.url, 'http://localhost').searchParams.get('serverId') || '' } catch {}
    if (qid && qid !== config.serverId) {
      return sendJson(res, 404, { ok: false, error: '服务器 ID 不匹配' });
    }
    return sendJson(res, 200, publicStatus());
  }

  if (pathname === '/api/bind/send' && req.method === 'POST') {
    const body = await readJsonBody(req);
    if (String(body.serverId || '') !== config.serverId) {
      return sendJson(res, 404, { ok: false, error: '服务器 ID 不匹配' });
    }
    const phone = String(body.phone || '').trim();
    if (!isValidPhone(phone)) return sendJson(res, 400, { ok: false, error: '手机号格式不正确' });
    if (!phoneAllowed(phone)) {
      return sendJson(res, 403, { ok: false, error: '该手机号未被管理员邀请，请联系服务器管理员' });
    }
    try {
      const r = await sendSmsCode(phone, 'bind');
      return sendJson(res, 200, { ok: true, devMode: r.devMode });
    } catch (e) {
      return sendJson(res, 400, { ok: false, error: e.message });
    }
  }

  if (pathname === '/api/bind/verify' && req.method === 'POST') {
    const body = await readJsonBody(req);
    if (String(body.serverId || '') !== config.serverId) {
      return sendJson(res, 404, { ok: false, error: '服务器 ID 不匹配' });
    }
    const phone = String(body.phone || '').trim();
    if (!phoneAllowed(phone)) {
      return sendJson(res, 403, { ok: false, error: '该手机号未被管理员邀请' });
    }
    try {
      await verifySmsCode(phone, body.code, 'bind');
    } catch (e) {
      return sendJson(res, 400, { ok: false, error: e.message });
    }
    const binding = ensureBinding(phone, body.device);
    return sendJson(res, 200, {
      ok: true,
      token: binding.token,
      serverId: config.serverId,
      serverName: config.serverName,
      phone,
      role: binding.role,
    });
  }

  if (pathname === '/api/bind/account' && req.method === 'POST') {
    const body = await readJsonBody(req);
    if (String(body.serverId || '') !== config.serverId) {
      return sendJson(res, 404, { ok: false, error: '服务器 ID 不匹配' });
    }
    const accountToken = String(body.accountToken || '').trim();
    if (!accountToken) return sendJson(res, 400, { ok: false, error: '缺少账号凭证' });
    let account;
    try {
      account = await fetchAccount(accountToken);
    } catch (e) {
      return sendJson(res, e.status || 502, { ok: false, error: e.message });
    }
    const phone = String(account.phone || '').trim();
    if (!isValidPhone(phone)) return sendJson(res, 400, { ok: false, error: '账号手机号无效' });
    if (!phoneAllowed(phone)) {
      return sendJson(res, 403, { ok: false, error: '该手机号未被管理员邀请，请联系服务器管理员' });
    }
    const binding = ensureBinding(phone, body.device);
    return sendJson(res, 200, {
      ok: true,
      token: binding.token,
      serverId: config.serverId,
      serverName: config.serverName,
      phone,
      role: binding.role,
    });
  }

  // 以下需要管理员登录
  const session = checkSession(req);
  if (!session) return sendJson(res, 401, { ok: false, error: '未登录或登录已过期' });

  if (pathname === '/api/status') {
    return sendJson(res, 200, adminStatus());
  }

  if (pathname === '/api/bind/admin/send' && req.method === 'POST') {
    const body = await readJsonBody(req);
    const phone = String(body.phone || '').trim();
    if (!isValidPhone(phone)) return sendJson(res, 400, { ok: false, error: '手机号格式不正确' });
    if (config.adminPhone && config.adminPhone !== phone) {
      return sendJson(res, 400, { ok: false, error: '管理员手机号已绑定，无法更换' });
    }
    try {
      await postAccountService('/api/auth/send-code', { phone });
      return sendJson(res, 200, { ok: true, devMode: false });
    } catch (e) {
      return sendJson(res, e.status || 502, { ok: false, error: e.message });
    }
  }

  if (pathname === '/api/bind/admin' && req.method === 'POST') {
    const body = await readJsonBody(req);
    const phone = String(body.phone || '').trim();
    if (!isValidPhone(phone)) return sendJson(res, 400, { ok: false, error: '手机号格式不正确' });
    if (config.adminPhone && config.adminPhone !== phone) {
      return sendJson(res, 400, { ok: false, error: '管理员手机号已绑定，无法更换' });
    }
    let login;
    try {
      login = await postAccountService('/api/auth/login', { phone, code: String(body.code || '').trim() });
    } catch (e) {
      return sendJson(res, e.status === 401 ? 400 : (e.status || 502), { ok: false, error: e.message });
    }
    if (!login.ok) return sendJson(res, 400, { ok: false, error: login.error || '验证码错误或已过期' });
    config.adminPhone = phone;
    let binding = config.bindings.find(b => b.phone === phone);
    if (!binding) {
      binding = { phone, token: makeToken(), role: 'admin', createdAt: Date.now(), device: 'web-admin' };
      config.bindings.push(binding);
    } else {
      binding.role = 'admin';
    }
    config.invites = config.invites.filter(i => i.phone !== phone);
    saveConfig();
    log('管理员手机号已绑定: ' + maskPhone(phone));
    return sendJson(res, 200, { ok: true });
  }

  if (pathname === '/api/invite/add' && req.method === 'POST') {
    const body = await readJsonBody(req);
    const phone = String(body.phone || '').trim();
    if (!isValidPhone(phone)) return sendJson(res, 400, { ok: false, error: '手机号格式不正确' });
    if (config.adminPhone === phone) return sendJson(res, 400, { ok: false, error: '该手机号已是管理员' });
    if (config.bindings.some(b => b.phone === phone)) return sendJson(res, 400, { ok: false, error: '该手机号已绑定' });
    if (!config.invites.some(i => i.phone === phone)) {
      config.invites.push({ phone, createdAt: Date.now() });
      saveConfig();
      log('已邀请手机号: ' + maskPhone(phone));
    }
    return sendJson(res, 200, { ok: true });
  }

  if (pathname === '/api/invite/remove' && req.method === 'POST') {
    const body = await readJsonBody(req);
    const phone = String(body.phone || '').trim();
    config.invites = config.invites.filter(i => i.phone !== phone);
    saveConfig();
    return sendJson(res, 200, { ok: true });
  }

  if (pathname === '/api/binding/remove' && req.method === 'POST') {
    const body = await readJsonBody(req);
    const phone = String(body.phone || '').trim();
    if (phone === config.adminPhone) return sendJson(res, 400, { ok: false, error: '不能移除管理员绑定' });
    config.bindings = config.bindings.filter(b => b.phone !== phone);
    saveConfig();
    return sendJson(res, 200, { ok: true });
  }

  if (pathname === '/api/sms/config' && req.method === 'POST') {
    const body = await readJsonBody(req);
    const baseUrl = String(body.baseUrl || '').trim().replace(/\/+$/, '');
    const apiKey = String(body.apiKey || '').trim();
    if (!/^https?:\/\/\S+$/i.test(baseUrl)) {
      return sendJson(res, 400, { ok: false, error: '请输入正确的短信服务地址（http/https）' });
    }
    config.smsService.baseUrl = baseUrl;
    if (apiKey) config.smsService.apiKey = apiKey;
    saveConfig();
    return sendJson(res, 200, { ok: true, smsConfigured: smsConfigured(), accountConfigured: accountConfigured() });
  }

  if (pathname === '/api/server/config' && req.method === 'POST') {
    const body = await readJsonBody(req);
    const name = String(body.serverName || '').trim();
    if (name) config.serverName = name.slice(0, 40);
    saveConfig();
    return sendJson(res, 200, { ok: true });
  }

  return sendJson(res, 404, { ok: false, error: '接口不存在' });
}

const ADMIN_HTML = String.raw`<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>晚霜联机服务器</title>
<style>
*{box-sizing:border-box}
body{margin:0;background:radial-gradient(circle at 20% 0%,#1b2440 0%,#0b0e18 55%,#05060a 100%);color:#e8ecf8;font-family:"Microsoft YaHei",system-ui,-apple-system,sans-serif;min-height:100vh}
.wrap{max-width:960px;margin:0 auto;padding:28px 18px 60px}
.card{background:rgba(255,255,255,.05);border:1px solid rgba(255,255,255,.1);border-radius:16px;padding:20px;backdrop-filter:blur(18px);box-shadow:0 12px 40px rgba(0,0,0,.35)}
h1{font-size:20px;margin:0}
.sub{color:#8b95ad;font-size:12px;margin-top:4px}
header{display:flex;align-items:center;gap:14px;margin-bottom:18px}
.logo{width:42px;height:42px;border-radius:12px;background:linear-gradient(135deg,#5b7cfa,#9a5bfa);display:flex;align-items:center;justify-content:center;font-weight:800}
.dot{width:9px;height:9px;border-radius:50%;background:#8b95ad;display:inline-block;margin-right:6px}
.dot.on{background:#37d67a;box-shadow:0 0 10px #37d67a}
.tabs{display:flex;gap:8px;margin-bottom:16px;flex-wrap:wrap}
.tab{padding:8px 16px;border-radius:10px;border:1px solid rgba(255,255,255,.1);background:rgba(255,255,255,.04);color:#cbd3e6;cursor:pointer;font-size:13px}
.tab.active{background:linear-gradient(135deg,#5b7cfa,#7b5bfa);border-color:transparent;color:#fff}
label{display:block;font-size:12px;color:#9aa4bd;margin:12px 0 6px}
input{width:100%;padding:10px 12px;border-radius:10px;border:1px solid rgba(255,255,255,.12);background:rgba(0,0,0,.28);color:#fff;font-size:13px;outline:none}
input:focus{border-color:#5b7cfa}
button{padding:10px 16px;border-radius:10px;border:none;background:linear-gradient(135deg,#5b7cfa,#7b5bfa);color:#fff;font-size:13px;cursor:pointer;font-weight:600}
button.ghost{background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.12);font-weight:400}
button.danger{background:rgba(255,80,100,.16);border:1px solid rgba(255,80,100,.35);color:#ff8d9d;font-weight:400}
button:disabled{opacity:.55;cursor:not-allowed}
.row{display:flex;gap:10px;flex-wrap:wrap;align-items:flex-end}
.row>div{flex:1;min-width:180px}
.msg{font-size:12px;margin-top:10px;min-height:16px}
.msg.err{color:#ff8d9d}.msg.ok{color:#5ee39b}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:12px;margin-top:6px}
.stat{background:rgba(0,0,0,.22);border:1px solid rgba(255,255,255,.08);border-radius:12px;padding:14px}
.stat .k{font-size:12px;color:#8b95ad}
.stat .v{font-size:24px;font-weight:800;margin-top:6px;color:#fff}
.stat .v.small{font-size:15px;font-family:monospace;word-break:break-all;color:#9fc0ff}
.list{margin-top:10px;display:flex;flex-direction:column;gap:8px}
.item{display:flex;align-items:center;gap:10px;padding:10px 12px;border-radius:10px;background:rgba(0,0,0,.22);border:1px solid rgba(255,255,255,.07);font-size:13px}
.item .meta{color:#8b95ad;font-size:11px}
.item .right{margin-left:auto;display:flex;gap:8px}
.badge{font-size:11px;padding:2px 8px;border-radius:999px;background:rgba(91,124,250,.2);color:#9fc0ff}
.badge.admin{background:rgba(255,190,60,.18);color:#ffd071}
.hint{font-size:12px;color:#8b95ad;line-height:1.7;margin-top:10px}
.mono{font-family:Consolas,monospace}
.hidden{display:none!important}
#loginView{max-width:420px;margin:8vh auto 0}
</style>
</head>
<body>
<div class="wrap">
  <div id="loginView" class="card">
    <header><div class="logo">晚</div><div><h1>晚霜联机服务器</h1><div class="sub">请输入服务器终端显示的临时密码</div></div></header>
    <label>临时密码</label>
    <input id="password" type="password" placeholder="终端中输出的临时密码" autocomplete="off">
    <div class="msg" id="loginMsg"></div>
    <button style="width:100%;margin-top:14px" onclick="doLogin()">登录管理后台</button>
    <div class="hint">临时密码在服务器安装完成或每次启动时打印在终端。<br>忘记密码可在服务器执行：<span class="mono">node server.js --reset-password</span></div>
  </div>

  <div id="appView" class="hidden">
    <header>
      <div class="logo">晚</div>
      <div style="flex:1">
        <h1 id="serverNameTitle">我的联机服务器</h1>
        <div class="sub"><span class="dot on" id="stateDot"></span><span id="stateText">运行中</span> · v<span id="verText"></span></div>
      </div>
      <button class="ghost" onclick="doLogout()">退出登录</button>
    </header>

    <div class="tabs">
      <div class="tab active" data-tab="overview" onclick="switchTab('overview')">概览</div>
      <div class="tab" data-tab="members" onclick="switchTab('members')">成员与邀请</div>
      <div class="tab" data-tab="settings" onclick="switchTab('settings')">设置</div>
    </div>

    <div class="card" id="tab-overview">
      <div class="grid">
        <div class="stat"><div class="k">服务器 ID（启动器填这个）</div><div class="v small" id="serverIdText">-</div><button class="ghost" style="margin-top:10px" onclick="copyId()">复制 ID</button></div>
        <div class="stat"><div class="k">在线用户</div><div class="v" id="usersText">0</div></div>
        <div class="stat"><div class="k">当前房间</div><div class="v" id="roomsText">0</div></div>
        <div class="stat"><div class="k">中继端口</div><div class="v small" id="relayPortText">-</div></div>
      </div>

      <div id="adminBindBox" class="hidden" style="margin-top:18px;border-top:1px solid rgba(255,255,255,.08);padding-top:6px">
        <div class="hint" style="color:#ffd071">尚未绑定管理员手机号。绑定后即可邀请其他玩家共同使用本服务器。</div>
        <div class="row" style="margin-top:8px">
          <div><label>管理员手机号</label><input id="adminPhone" placeholder="11 位手机号" maxlength="11"></div>
          <div><label>短信验证码</label><input id="adminCode" placeholder="6 位验证码" maxlength="6"></div>
          <button class="ghost" onclick="sendAdminCode()">获取验证码</button>
          <button onclick="bindAdmin()">绑定管理员</button>
        </div>
      </div>

      <div class="hint">玩家在启动器「联机 → 我的服务器 → 添加服务器」中填入本服务器 ID，获取验证码并完成手机号验证即可添加。</div>
      <div class="msg" id="overviewMsg"></div>
    </div>

    <div class="card hidden" id="tab-members">
      <div class="row">
        <div><label>邀请手机号（被邀请的玩家才能绑定本服务器）</label><input id="invitePhone" placeholder="11 位手机号" maxlength="11"></div>
        <button onclick="addInvite()">邀请</button>
      </div>
      <div class="msg" id="inviteMsg"></div>
      <label style="margin-top:18px">已绑定成员</label>
      <div class="list" id="bindingList"></div>
      <label style="margin-top:18px">待绑定邀请</label>
      <div class="list" id="inviteList"></div>
    </div>

    <div class="card hidden" id="tab-settings">
      <label>服务器 ID（设备唯一 ID）</label>
      <div class="row">
        <div><input id="settingsServerId" readonly style="font-family:monospace"></div>
        <button class="ghost" onclick="copyId()">复制</button>
      </div>
      <label>服务器名称</label>
      <div class="row">
        <div><input id="serverNameInput" placeholder="服务器名称" maxlength="40"></div>
        <button onclick="saveServerName()">保存名称</button>
      </div>
      <div class="msg" id="nameMsg"></div>

      <div style="border-top:1px solid rgba(255,255,255,.08);margin:18px 0 6px;padding-top:14px">
        <div style="font-weight:700;font-size:14px">短信认证服务</div>
        <div class="hint" id="smsState">未配置时将使用开发模式：验证码打印在服务器终端。</div>
      </div>
      <label>服务地址</label>
      <input id="smsBaseUrl" placeholder="http://43.108.54.93:6666">
      <label>旧版短信 API Key（可留空）</label>
      <input id="smsApiKey" type="password" placeholder="已配置时留空保持不变">
      <div class="hint">账号登录与服务器绑定只需要服务地址；API Key 仅旧版短信发送接口使用，普通玩家无需配置。</div>
      <div class="msg" id="smsMsg"></div>
      <button style="margin-top:12px" onclick="saveSms()">保存短信配置</button>
    </div>
  </div>
</div>

<script>
(function(){
  var token = localStorage.getItem('wsl_relay_token') || '';
  var status = null;
  var devHintShown = false;

  function $(id){ return document.getElementById(id); }
  function api(path, method, body){
    var headers = { 'Content-Type': 'application/json' };
    if (token) headers['Authorization'] = 'Bearer ' + token;
    return fetch(path, { method: method || 'GET', headers: headers, body: body ? JSON.stringify(body) : undefined })
      .then(function(r){ return r.json().catch(function(){ return {} }).then(function(j){ if (!r.ok) { var e = new Error(j.error || ('HTTP ' + r.status)); e.status = r.status; throw e; } return j; }); });
  }
  function showMsg(id, text, ok){
    var el = $(id); if (!el) return;
    el.textContent = text || '';
    el.className = 'msg ' + (text ? (ok ? 'ok' : 'err') : '');
  }
  function esc(s){
    return String(s == null ? '' : s).replace(/[&<>"']/g, function(c){ return ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'})[c]; });
  }

  window.doLogin = function(){
    var pwd = $('password').value.trim();
    if (!pwd) return showMsg('loginMsg', '请输入临时密码');
    api('/api/login', 'POST', { password: pwd }).then(function(r){
      token = r.token; localStorage.setItem('wsl_relay_token', token);
      $('loginView').classList.add('hidden'); $('appView').classList.remove('hidden');
      refresh();
    }).catch(function(e){ showMsg('loginMsg', e.message); });
  };
  window.doLogout = function(){
    api('/api/logout', 'POST').catch(function(){});
    token = ''; localStorage.removeItem('wsl_relay_token');
    $('appView').classList.add('hidden'); $('loginView').classList.remove('hidden');
  };
  window.switchTab = function(name){
    ['overview','members','settings'].forEach(function(t){
      $('tab-' + t).classList.toggle('hidden', t !== name);
    });
    document.querySelectorAll('.tab').forEach(function(el){ el.classList.toggle('active', el.dataset.tab === name); });
  };
  window.copyId = function(){
    var id = status ? status.serverId : '';
    if (!id) return;
    if (navigator.clipboard) navigator.clipboard.writeText(id).then(function(){ showMsg('overviewMsg','服务器 ID 已复制', true); });
  };

  function render(){
    if (!status) return;
    $('serverNameTitle').textContent = status.serverName || '我的联机服务器';
    $('verText').textContent = status.version || '';
    $('serverIdText').textContent = status.serverId;
    $('settingsServerId').value = status.serverId;
    $('usersText').textContent = status.users;
    $('roomsText').textContent = status.rooms;
    $('relayPortText').textContent = status.relayPort;
    $('serverNameInput').value = status.serverName || '';
    $('adminBindBox').classList.toggle('hidden', !!status.adminPhone);
    $('smsBaseUrl').value = status.smsBaseUrl || '';
    $('smsState').textContent = status.smsConfigured
      ? '短信认证服务已连接，验证码将通过统一服务发送。'
      : (status.accountConfigured
          ? '账号服务已连接，账号登录与服务器绑定可用；旧版短信 API Key 未配置。'
          : '未配置短信认证服务，当前为开发模式：验证码打印在服务器终端。');

    var bl = $('bindingList');
    if (!status.bindings.length) bl.innerHTML = '<div class="hint">暂无绑定成员</div>';
    else bl.innerHTML = status.bindings.map(function(b){
      return '<div class="item"><span>' + esc(b.phone) + '</span><span class="badge ' + (b.role === 'admin' ? 'admin' : '') + '">' + (b.role === 'admin' ? '管理员' : '成员') + '</span>' +
        '<span class="meta">' + new Date(b.createdAt).toLocaleString() + '</span>' +
        (b.role === 'admin' ? '' : '<span class="right"><button class="danger" onclick="removeBinding(\'' + esc(b.phone) + '\')">移除</button></span>') + '</div>';
    }).join('');

    var il = $('inviteList');
    if (!status.invites.length) il.innerHTML = '<div class="hint">暂无待绑定邀请</div>';
    else il.innerHTML = status.invites.map(function(i){
      return '<div class="item"><span>' + esc(i.phone) + '</span><span class="badge">待绑定</span>' +
        '<span class="meta">' + new Date(i.createdAt).toLocaleString() + '</span>' +
        '<span class="right"><button class="danger" onclick="removeInvite(\'' + esc(i.phone) + '\')">取消</button></span></div>';
    }).join('');
  }

  function refresh(){
    api('/api/status').then(function(r){
      status = r;
      $('loginView').classList.add('hidden'); $('appView').classList.remove('hidden');
      render();
    }).catch(function(e){
      if (e.status === 401) {
        token = ''; localStorage.removeItem('wsl_relay_token');
        $('appView').classList.add('hidden'); $('loginView').classList.remove('hidden');
      }
    });
  }

  window.sendAdminCode = function(){
    var phone = $('adminPhone').value.trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) return showMsg('overviewMsg', '请输入正确的手机号');
    api('/api/bind/admin/send', 'POST', { phone: phone }).then(function(r){
      showMsg('overviewMsg', r.devMode ? '开发模式：验证码已打印在服务器终端' : '验证码已发送', true);
    }).catch(function(e){ showMsg('overviewMsg', e.message); });
  };
  window.bindAdmin = function(){
    var phone = $('adminPhone').value.trim();
    var code = $('adminCode').value.trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) return showMsg('overviewMsg', '请输入正确的手机号');
    if (!/^\d{6}$/.test(code)) return showMsg('overviewMsg', '请输入 6 位验证码');
    api('/api/bind/admin', 'POST', { phone: phone, code: code }).then(function(){
      showMsg('overviewMsg', '管理员绑定成功', true);
      refresh();
    }).catch(function(e){ showMsg('overviewMsg', e.message); });
  };
  window.addInvite = function(){
    var phone = $('invitePhone').value.trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) return showMsg('inviteMsg', '请输入正确的手机号');
    api('/api/invite/add', 'POST', { phone: phone }).then(function(){
      $('invitePhone').value = '';
      showMsg('inviteMsg', '已邀请 ' + phone, true);
      refresh();
    }).catch(function(e){ showMsg('inviteMsg', e.message); });
  };
  window.removeInvite = function(phone){
    api('/api/invite/remove', 'POST', { phone: phone }).then(refresh).catch(function(e){ showMsg('inviteMsg', e.message); });
  };
  window.removeBinding = function(phone){
    if (!confirm('确定移除该成员的绑定吗？')) return;
    api('/api/binding/remove', 'POST', { phone: phone }).then(refresh).catch(function(e){ showMsg('inviteMsg', e.message); });
  };
  window.saveServerName = function(){
    var name = $('serverNameInput').value.trim();
    if (!name) return showMsg('nameMsg', '请输入服务器名称');
    api('/api/server/config', 'POST', { serverName: name }).then(function(){
      showMsg('nameMsg', '已保存', true);
      refresh();
    }).catch(function(e){ showMsg('nameMsg', e.message); });
  };
  window.saveSms = function(){
    var cfg = {
      baseUrl: $('smsBaseUrl').value.trim(),
      apiKey: $('smsApiKey').value.trim()
    };
    if (!/^https?:\/\//i.test(cfg.baseUrl)) return showMsg('smsMsg', '请输入正确的服务地址');
    api('/api/sms/config', 'POST', cfg).then(function(r){
      $('smsApiKey').value = '';
      var msg = r.smsConfigured ? '短信服务配置已保存并生效' : (r.accountConfigured ? '账号服务已保存，账号登录/绑定可用；旧版短信未启用' : '已保存');
      showMsg('smsMsg', msg, !!(r.smsConfigured || r.accountConfigured));
      refresh();
    }).catch(function(e){ showMsg('smsMsg', e.message); });
  };

  if (token) refresh(); else { $('loginView').classList.remove('hidden'); }
  setInterval(function(){ if (token) refresh(); }, 3000);
})();
</script>
</body>
</html>`;

const httpServer = http.createServer(async (req, res) => {
  let pathname = '/';
  try { pathname = new URL(req.url, 'http://localhost').pathname; } catch {}

  if (pathname === '/' || pathname === '/index.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
    return res.end(ADMIN_HTML);
  }
  if (pathname === '/favicon.ico') {
    res.writeHead(204);
    return res.end();
  }
  if (pathname.startsWith('/api/')) {
    try {
      await handleApi(req, res, pathname);
    } catch (e) {
      log('API 异常:', e.message);
      if (!res.headersSent) sendJson(res, 500, { ok: false, error: '服务器内部错误' });
    }
    return;
  }
  sendJson(res, 404, { ok: false, error: '页面不存在' });
});

httpServer.on('error', (e) => {
  log('HTTP 服务启动失败:', e.message);
  if (e.code === 'EADDRINUSE') log('端口 ' + HTTP_PORT + ' 已被占用，可通过 WSL_RELAY_HTTP_PORT 修改');
  process.exit(1);
});
relayServer.on('error', (e) => {
  log('中继服务启动失败:', e.message);
  if (e.code === 'EADDRINUSE') log('端口 ' + RELAY_PORT + ' 已被占用，可通过 WSL_RELAY_TCP_PORT 修改');
  process.exit(1);
});

relayServer.listen(RELAY_PORT, '0.0.0.0', () => {
  log('中继服务已启动，端口 ' + RELAY_PORT);
});

httpServer.listen(HTTP_PORT, '0.0.0.0', () => {
  const ips = Object.values(os.networkInterfaces()).flat().filter(i => i && i.family === 'IPv4' && !i.internal).map(i => i.address);
  const lines = [
    '',
    '============================================',
    ' 晚霜联机中继服务器 v' + VERSION,
    ' 服务器 ID : ' + config.serverId,
    ' 临时密码  : ' + config.tempPassword,
    ' 管理后台  : http://' + (ips[0] || '127.0.0.1') + ':' + HTTP_PORT,
    ' 中继端口  : ' + RELAY_PORT,
    ' 账号服务  : ' + (accountConfigured() ? '已连接（账号登录/绑定可用）' : '未配置'),
    ' 旧版短信  : ' + (smsConfigured() ? '已连接' : '开发模式（验证码输出到终端）'),
    '============================================',
    '',
  ];
  console.log(lines.join('\n'));
  try { fs.appendFileSync(LOG_FILE, lines.join('\n') + '\n'); } catch {}
  try { fs.writeFileSync(path.join(DATA_DIR, 'startup.log'), lines.join('\n') + '\n'); } catch {}
});
