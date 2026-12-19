#!/usr/bin/env node
'use strict';

/**
 * 晚霜联机中继服务器
 *
 * 全项目端口约定：
 * - 8666：本服务器网页管理后台 + 绑定/状态 API（各服务器 HTTP API 统一用 8666）
 * - 6667：游戏流量中继（TCP）
 * - 25565：客机启动器本地代理端口（游戏连 127.0.0.1 或 LAN 列表入口）
 * - UDP 4445 / 组播 224.0.2.60：MC 局域网发现（协议常量）
 * - 6666 已废弃（浏览器不安全端口），统一账号/短信服务仍保留其兼容监听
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
const HTTP_PORT = parseInt(process.env.WSL_RELAY_HTTP_PORT || '8666', 10);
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
      baseUrl: process.env.WSL_SMS_URL || 'http://wanshuanglauncher.shejiaoquan.top:8666',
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
      // 只通知该玩家关闭对应的游戏连接（例如列表探测/重连），保留整个中继会话。
      // 旧实现直接 end 客机 socket，会导致一次无害的探测断连把客机本地代理一起关掉，
      // 之后游戏再连接就变成 Connection refused。
      const guest = room.guests.get(stream);
      if (guest) sendFrame(guest, FRAME_CLOSE, 0);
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

const BRAND_LOGO = 'data:image/png;base64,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';
const ADMIN_HTML = String.raw`<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>晚霜联机服务器</title>
<style>
*{box-sizing:border-box}
:root{
  --bg:#05070b;--text:#eef4fb;--muted:#94a2b5;--muted-2:#6b7889;
  --stroke:rgba(255,255,255,.10);--stroke-2:rgba(255,255,255,.16);
  --glass:rgba(255,255,255,.055);--glass-2:rgba(255,255,255,.032);
  --accent:#a7f3d8;--accent-2:#7cc7ff;--accent-ink:#03171a;
  --ok:#8ef0b8;--warn:#ffd08a;--danger:#ff9aa8;
  --radius:24px;--shadow:0 28px 80px rgba(0,0,0,.45);
}
html{color-scheme:dark}
body{
  margin:0;min-height:100vh;color:var(--text);
  font-family:"Aptos","Segoe UI Variable Text","PingFang SC","Hiragino Sans GB","Microsoft YaHei",sans-serif;
  background:
    radial-gradient(1100px 680px at 8% -12%,rgba(124,199,255,.15),transparent 62%),
    radial-gradient(900px 620px at 102% 0%,rgba(167,243,216,.10),transparent 58%),
    linear-gradient(180deg,#080b11 0%,#05070b 55%,#04060a 100%);
  -webkit-font-smoothing:antialiased;
}
body::before{
  content:"";position:fixed;inset:0;pointer-events:none;z-index:0;opacity:.035;
  background-image:url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='140' height='140'%3E%3Cfilter id='n'%3E%3CfeTurbulence type='fractalNoise' baseFrequency='.9' numOctaves='2'/%3E%3C/filter%3E%3Crect width='140' height='140' filter='url(%23n)' opacity='.6'/%3E%3C/svg%3E");
}
.ambient{position:fixed;inset:0;pointer-events:none;z-index:0;overflow:hidden}
.ambient::before,.ambient::after{content:"";position:absolute;width:460px;height:460px;border-radius:50%;filter:blur(100px);opacity:.16}
.ambient::before{background:#7cc7ff;top:-180px;left:-140px}
.ambient::after{background:#a7f3d8;bottom:-220px;right:-160px;opacity:.11}
.wrap{position:relative;z-index:1;max-width:1080px;margin:0 auto;padding:42px 22px 70px}
.glass{
  background:linear-gradient(180deg,rgba(255,255,255,.072),rgba(255,255,255,.032));
  border:1px solid var(--stroke);border-radius:var(--radius);
  backdrop-filter:blur(28px) saturate(140%);-webkit-backdrop-filter:blur(28px) saturate(140%);
  box-shadow:var(--shadow),inset 0 1px 0 rgba(255,255,255,.08);
}
.glass-soft{
  background:var(--glass-2);border:1px solid rgba(255,255,255,.075);border-radius:18px;
  backdrop-filter:blur(18px);-webkit-backdrop-filter:blur(18px);
}
.hidden{display:none!important}
.brand{display:flex;align-items:center;gap:14px;min-width:0}
.logo{
  width:46px;height:46px;border-radius:15px;flex:0 0 auto;overflow:hidden;
  background-color:#0c1712;background-image:url("${BRAND_LOGO}");
  background-size:196% 196%;background-position:center;background-repeat:no-repeat;
  box-shadow:0 12px 30px rgba(124,199,255,.16),inset 0 0 0 1px rgba(255,255,255,.14);
}
.eyebrow{font-size:10px;letter-spacing:.22em;color:var(--muted-2);text-transform:uppercase;margin-bottom:4px}
h1,h2,h3,p{margin:0}
h1{font-size:26px;font-weight:700;letter-spacing:-.02em;line-height:1.2}
h2{font-size:20px;font-weight:700;letter-spacing:-.02em}
h3{font-size:15px;font-weight:650;letter-spacing:-.01em}
.sub{color:var(--muted);font-size:12px;line-height:1.7;margin-top:4px}
.status-line{display:flex;align-items:center;gap:8px;font-size:11.5px;color:var(--muted);margin-top:7px}
.sep{color:var(--muted-2);opacity:.7}
.dot{width:8px;height:8px;border-radius:50%;background:var(--muted-2);display:inline-block;flex:0 0 auto}
.dot.on{background:var(--ok);box-shadow:0 0 0 4px rgba(142,240,184,.10),0 0 14px rgba(142,240,184,.55)}
.topbar{display:flex;align-items:center;justify-content:space-between;gap:18px;margin-bottom:26px}
.tabs{
  display:inline-flex;gap:4px;padding:5px;margin-bottom:20px;border-radius:16px;
  background:rgba(255,255,255,.035);border:1px solid var(--stroke);
  backdrop-filter:blur(20px);-webkit-backdrop-filter:blur(20px);
}
.tab{
  border:0;background:transparent;color:var(--muted);padding:9px 18px;border-radius:12px;
  font-size:13px;font-weight:500;letter-spacing:.01em;cursor:pointer;transition:.18s ease;
}
.tab:hover{color:var(--text);background:rgba(255,255,255,.045)}
.tab.active{
  color:var(--text);background:linear-gradient(180deg,rgba(255,255,255,.14),rgba(255,255,255,.065));
  box-shadow:0 8px 22px rgba(0,0,0,.28),inset 0 1px 0 rgba(255,255,255,.14);
}
.panel{padding:26px;margin-bottom:18px;animation:rise .55s cubic-bezier(.2,.7,.2,1) both}
.overview-head{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;margin-bottom:22px}
.section-kicker{font-size:10px;letter-spacing:.20em;color:var(--muted-2);text-transform:uppercase;margin-bottom:6px}
.status-chip{
  display:inline-flex;align-items:center;gap:8px;padding:8px 12px;border-radius:999px;
  font-size:11.5px;color:var(--ok);background:rgba(142,240,184,.07);
  border:1px solid rgba(142,240,184,.16);white-space:nowrap;
}
.metrics{display:grid;grid-template-columns:1.4fr repeat(3,1fr);gap:12px}
.metric{
  position:relative;display:flex;flex-direction:column;justify-content:space-between;gap:14px;
  min-height:132px;padding:18px;border-radius:18px;overflow:hidden;
  background:rgba(255,255,255,.032);border:1px solid rgba(255,255,255,.07);
}
.metric::after{
  content:"";position:absolute;inset:auto -30% -70% auto;width:150px;height:150px;border-radius:50%;
  background:radial-gradient(circle,rgba(124,199,255,.14),transparent 70%);pointer-events:none;
}
.metric-top{display:flex;align-items:flex-start;justify-content:space-between;gap:10px}
.metric-label{font-size:10.5px;letter-spacing:.14em;text-transform:uppercase;color:var(--muted-2)}
.metric-value{font-size:38px;font-weight:700;line-height:1;letter-spacing:-.04em;font-variant-numeric:tabular-nums}
.metric-value.id-value{font-size:17px;line-height:1.55;letter-spacing:.04em;word-break:break-all;color:#cfe4ff;font-weight:600}
.metric-icon{
  width:34px;height:34px;border-radius:11px;display:grid;place-items:center;flex:0 0 auto;
  color:var(--accent);background:rgba(167,243,216,.07);border:1px solid rgba(167,243,216,.14);
}
.metric-icon svg{width:17px;height:17px}
.metric-foot{font-size:11px;color:var(--muted-2)}
.setup{
  display:grid;grid-template-columns:1.05fr 1.45fr;gap:20px;margin-top:18px;padding:20px;
  border-radius:20px;border:1px solid rgba(255,208,138,.16);
  background:linear-gradient(180deg,rgba(255,208,138,.07),rgba(255,255,255,.025));
}
.setup-intro{display:flex;flex-direction:column;align-items:flex-start;gap:8px}
.setup-intro h3{margin-top:2px}
.pill{
  display:inline-flex;align-items:center;gap:6px;padding:4px 9px;border-radius:999px;
  font-size:10px;letter-spacing:.08em;color:var(--muted);background:rgba(255,255,255,.05);
  border:1px solid rgba(255,255,255,.09);text-transform:uppercase;
}
.pill.warn{color:var(--warn);background:rgba(255,208,138,.08);border-color:rgba(255,208,138,.18)}
.pill.ok-pill{color:var(--ok);background:rgba(142,240,184,.06);border-color:rgba(142,240,184,.14)}
.setup-form{display:grid;grid-template-columns:1fr 1fr;gap:12px;align-content:start}
.setup-actions{grid-column:1/-1;display:flex;gap:10px;justify-content:flex-end;flex-wrap:wrap}
.field{display:flex;flex-direction:column;gap:7px;min-width:0}
.field.grow{flex:1}
.field label,.field>label{font-size:11.5px;color:var(--muted);letter-spacing:.02em}
input{
  width:100%;padding:11px 13px;border-radius:12px;border:1px solid var(--stroke);
  background:rgba(3,7,12,.45);color:var(--text);font-size:13px;font-family:inherit;
  outline:none;transition:border-color .18s ease,box-shadow .18s ease,background .18s ease;
}
input::placeholder{color:#586676}
input:focus{border-color:rgba(124,199,255,.55);box-shadow:0 0 0 4px rgba(124,199,255,.10);background:rgba(3,7,12,.6)}
input[readonly]{color:var(--muted);background:rgba(255,255,255,.025)}
button{
  border:1px solid transparent;border-radius:12px;padding:11px 18px;font-family:inherit;
  font-size:13px;font-weight:600;letter-spacing:.01em;cursor:pointer;color:var(--text);
  transition:transform .18s ease,background .18s ease,border-color .18s ease,filter .18s ease;
}
button:hover{transform:translateY(-1px);filter:brightness(1.04)}
button:active{transform:translateY(0)}
button:disabled{opacity:.5;cursor:not-allowed;transform:none}
button:focus-visible,input:focus-visible{outline:2px solid rgba(124,199,255,.7);outline-offset:2px}
.primary{
  background:linear-gradient(135deg,var(--accent),var(--accent-2));color:var(--accent-ink);
  box-shadow:0 12px 26px rgba(124,199,255,.18),inset 0 1px 0 rgba(255,255,255,.45);
}
.ghost{background:rgba(255,255,255,.05);border-color:var(--stroke);color:var(--text);font-weight:500}
.ghost:hover{background:rgba(255,255,255,.08);border-color:var(--stroke-2)}
.danger{background:rgba(255,120,140,.10);border-color:rgba(255,120,140,.26);color:var(--danger);font-weight:500}
.sm{padding:7px 12px;border-radius:10px;font-size:12px}
.block{width:100%}
.msg{font-size:12px;min-height:16px;margin-top:9px}
.msg.err{color:var(--danger)}
.msg.ok{color:var(--ok)}
.guide{display:grid;grid-template-columns:repeat(3,1fr);gap:12px;margin-top:20px}
.guide-step{
  display:flex;gap:12px;padding:15px;border-radius:16px;
  background:rgba(255,255,255,.022);border:1px solid rgba(255,255,255,.06);
}
.step-num{font-family:"SFMono-Regular","Cascadia Code",Consolas,monospace;font-size:11px;color:var(--accent);letter-spacing:.08em;padding-top:2px}
.guide-step strong{display:block;font-size:12.5px;font-weight:600;margin-bottom:4px}
.guide-step p{font-size:11.5px;color:var(--muted);line-height:1.65}
.section-head{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;margin-bottom:18px}
.invite-bar{display:flex;align-items:flex-end;gap:12px;padding:16px;border-radius:18px;background:rgba(255,255,255,.025);border:1px solid rgba(255,255,255,.07)}
.columns{display:grid;grid-template-columns:1fr 1fr;gap:14px;margin-top:18px}
.list-panel{padding:16px;border-radius:18px;background:rgba(255,255,255,.022);border:1px solid rgba(255,255,255,.06)}
.list-head{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:10px}
.list{display:flex;flex-direction:column;gap:8px}
.item{
  display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:11px 12px;border-radius:12px;
  background:rgba(255,255,255,.03);border:1px solid rgba(255,255,255,.06);font-size:13px;
  transition:background .18s ease,border-color .18s ease;
}
.item:hover{background:rgba(255,255,255,.05);border-color:rgba(255,255,255,.10)}
.item .meta{color:var(--muted-2);font-size:11px}
.item .right{margin-left:auto;display:flex;gap:8px}
.badge{font-size:10.5px;padding:3px 8px;border-radius:999px;background:rgba(124,199,255,.10);color:#9fc8ff;border:1px solid rgba(124,199,255,.16)}
.badge.admin{background:rgba(255,208,138,.10);color:var(--warn);border-color:rgba(255,208,138,.18)}
.hint{font-size:11.5px;color:var(--muted);line-height:1.75;margin-top:10px}
.hint .mono{color:#b9c8d9}
.mono{font-family:"SFMono-Regular","Cascadia Code","JetBrains Mono",Consolas,monospace;font-variant-numeric:tabular-nums}
.login-card{max-width:440px;margin:9vh auto 0;padding:30px;animation:rise .6s cubic-bezier(.2,.7,.2,1) both}
.login-brand{margin-bottom:22px}
.login-card .hint{margin-top:16px}
.settings-grid{display:grid;grid-template-columns:1fr 1fr;gap:14px}
.settings-card{padding:18px;border-radius:18px;background:rgba(255,255,255,.025);border:1px solid rgba(255,255,255,.065)}
.settings-head{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:8px}
.settings-card .field{margin-top:12px}
.settings-card .msg{min-height:0}
.settings-card button{margin-top:12px}
.service-card{margin-top:14px}
.service-card .field{margin-top:12px}
.foot{display:flex;justify-content:center;gap:8px;margin-top:26px;color:var(--muted-2);font-size:11px;letter-spacing:.08em}
@keyframes rise{from{opacity:0;transform:translateY(12px)}to{opacity:1;transform:none}}
@media (max-width:860px){
  .metrics{grid-template-columns:1fr 1fr}
  .setup{grid-template-columns:1fr}
  .columns,.settings-grid{grid-template-columns:1fr}
  .guide{grid-template-columns:1fr}
  .topbar{align-items:flex-start}
}
@media (max-width:560px){
  .wrap{padding:26px 14px 48px}
  .panel{padding:20px}
  h1{font-size:22px}
  .metrics{grid-template-columns:1fr}
  .setup-form,.invite-bar{grid-template-columns:1fr;flex-direction:column;align-items:stretch}
  .setup-actions{justify-content:stretch}
  .setup-actions button{flex:1}
  .tabs{display:flex;width:100%;overflow:auto}
  .tab{flex:1;white-space:nowrap;padding:9px 12px}
  .topbar{flex-direction:column}
  .topbar>button{width:100%}
}
@media (prefers-reduced-motion:reduce){*{animation:none!important;transition:none!important}}
</style>
</head>
<body>
<div class="ambient"></div>
<div class="wrap">
  <section id="loginView" class="login-card glass">
    <div class="brand login-brand">
      <div class="logo" role="img" aria-label="晚霜"></div>
      <div>
        <div class="eyebrow">WANSHUANG RELAY</div>
        <h1>晚霜联机服务器</h1>
        <p class="sub">请输入服务器终端显示的临时密码</p>
      </div>
    </div>
    <div class="field">
      <label for="password">临时密码</label>
      <input id="password" type="password" placeholder="终端中输出的临时密码" autocomplete="off">
    </div>
    <div class="msg" id="loginMsg"></div>
    <button class="primary block" onclick="doLogin()">进入管理后台</button>
    <div class="hint">临时密码在服务器安装完成或每次启动时打印在终端。<br>忘记密码可执行 <span class="mono">node server.js --reset-password</span></div>
  </section>

  <div id="appView" class="hidden">
    <header class="topbar">
      <div class="brand">
        <div class="logo" role="img" aria-label="晚霜"></div>
        <div>
          <div class="eyebrow">WANSHUANG RELAY</div>
          <h1 id="serverNameTitle">我的联机服务器</h1>
          <div class="status-line"><span class="dot on" id="stateDot"></span><span id="stateText">运行中</span><span class="sep">/</span><span>v<span id="verText"></span></span></div>
        </div>
      </div>
      <button class="ghost" onclick="doLogout()">退出登录</button>
    </header>

    <nav class="tabs">
      <button class="tab active" data-tab="overview" onclick="switchTab('overview')">概览</button>
      <button class="tab" data-tab="members" onclick="switchTab('members')">成员与邀请</button>
      <button class="tab" data-tab="settings" onclick="switchTab('settings')">设置</button>
    </nav>

    <main>
      <section class="panel glass" id="tab-overview">
        <div class="overview-head">
          <div>
            <div class="section-kicker">SERVER OVERVIEW</div>
            <h2>运行概览</h2>
            <p class="sub">实时状态每 3 秒自动刷新</p>
          </div>
          <div class="status-chip"><span class="dot on"></span> 在线</div>
        </div>

        <div class="metrics">
          <div class="metric">
            <div class="metric-top">
              <span class="metric-label">服务器 ID</span>
              <span class="metric-icon mono">#</span>
            </div>
            <div class="metric-value mono id-value" id="serverIdText">-</div>
            <button class="ghost sm" style="align-self:flex-start" onclick="copyId()">复制 ID</button>
          </div>
          <div class="metric">
            <div class="metric-top">
              <span class="metric-label">在线用户</span>
              <span class="metric-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><path d="M16 19v-1.5a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4V19"/><circle cx="9" cy="7" r="3.2"/><path d="M22 19v-1.5a4 4 0 0 0-3-3.87"/><path d="M16 4.13a3.2 3.2 0 0 1 0 6.2"/></svg></span>
            </div>
            <div class="metric-value" id="usersText">0</div>
            <div class="metric-foot">当前连接</div>
          </div>
          <div class="metric">
            <div class="metric-top">
              <span class="metric-label">当前房间</span>
              <span class="metric-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7" rx="2"/><rect x="14" y="3" width="7" height="7" rx="2"/><rect x="3" y="14" width="7" height="7" rx="2"/><rect x="14" y="14" width="7" height="7" rx="2"/></svg></span>
            </div>
            <div class="metric-value" id="roomsText">0</div>
            <div class="metric-foot">进行中的联机</div>
          </div>
          <div class="metric">
            <div class="metric-top">
              <span class="metric-label">中继端口</span>
              <span class="metric-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3v6"/><path d="M8 9h8"/><path d="M7 9v4a5 5 0 0 0 10 0V9"/><path d="M12 18v3"/></svg></span>
            </div>
            <div class="metric-value mono" id="relayPortText">-</div>
            <div class="metric-foot">TCP 联机端口</div>
          </div>
        </div>

        <div id="adminBindBox" class="setup hidden">
          <div class="setup-intro">
            <span class="pill warn">首次设置</span>
            <h3>绑定管理员手机号</h3>
            <p class="sub">绑定后即可邀请玩家共同使用这台中继服务器。</p>
          </div>
          <div class="setup-form">
            <div class="field"><label for="adminPhone">管理员手机号</label><input id="adminPhone" placeholder="11 位手机号" maxlength="11"></div>
            <div class="field"><label for="adminCode">短信验证码</label><input id="adminCode" placeholder="6 位验证码" maxlength="6"></div>
            <div class="setup-actions">
              <button class="ghost" onclick="sendAdminCode()">获取验证码</button>
              <button class="primary" onclick="bindAdmin()">绑定管理员</button>
            </div>
          </div>
        </div>

        <div class="guide">
          <div class="guide-step"><span class="step-num">01</span><div><strong>复制服务器 ID</strong><p>在启动器「联机 → 我的服务器 → 添加服务器」中填入。</p></div></div>
          <div class="guide-step"><span class="step-num">02</span><div><strong>手机号验证</strong><p>管理员或已邀请的手机号会收到验证码。</p></div></div>
          <div class="guide-step"><span class="step-num">03</span><div><strong>开始联机</strong><p>进入游戏后开放局域网，房间会自动出现在启动器。</p></div></div>
        </div>
        <div class="msg" id="overviewMsg"></div>
      </section>

      <section class="panel glass hidden" id="tab-members">
        <div class="section-head">
          <div>
            <div class="section-kicker">MEMBERS</div>
            <h2>成员与邀请</h2>
            <p class="sub">只有管理员和已邀请的手机号才能绑定这台服务器。</p>
          </div>
        </div>

        <div class="invite-bar">
          <div class="field grow"><label for="invitePhone">邀请手机号</label><input id="invitePhone" placeholder="11 位手机号" maxlength="11"></div>
          <button class="primary" onclick="addInvite()">发送邀请</button>
        </div>
        <div class="msg" id="inviteMsg"></div>

        <div class="columns">
          <div class="list-panel">
            <div class="list-head"><h3>已绑定成员</h3><span class="badge">BOUND</span></div>
            <div class="list" id="bindingList"></div>
          </div>
          <div class="list-panel">
            <div class="list-head"><h3>待绑定邀请</h3><span class="badge">PENDING</span></div>
            <div class="list" id="inviteList"></div>
          </div>
        </div>
      </section>

      <section class="panel glass hidden" id="tab-settings">
        <div class="section-head">
          <div>
            <div class="section-kicker">SETTINGS</div>
            <h2>服务器设置</h2>
            <p class="sub">名称、设备 ID 与统一账号服务配置。</p>
          </div>
        </div>

        <div class="settings-grid">
          <div class="settings-card">
            <div class="settings-head"><h3>服务器名称</h3><span class="pill">显示名称</span></div>
            <p class="sub">会显示在启动器的服务器列表中。</p>
            <div class="field"><label for="serverNameInput">名称</label><input id="serverNameInput" placeholder="服务器名称" maxlength="40"></div>
            <button class="primary" onclick="saveServerName()">保存名称</button>
            <div class="msg" id="nameMsg"></div>
          </div>
          <div class="settings-card">
            <div class="settings-head"><h3>服务器 ID</h3><span class="pill">唯一标识</span></div>
            <p class="sub">玩家添加服务器时需要填写这个 ID。</p>
            <div class="field"><input id="settingsServerId" readonly class="mono"></div>
            <button class="ghost" onclick="copyId()">复制 ID</button>
          </div>
        </div>

        <div class="settings-card service-card">
          <div class="settings-head"><h3>统一账号服务</h3><span class="pill ok-pill">账号绑定</span></div>
          <p class="sub" id="smsState">未配置时将使用开发模式：验证码打印在服务器终端。</p>
          <div class="field"><label for="smsBaseUrl">服务地址</label><input id="smsBaseUrl" placeholder="http://wanshuanglauncher.shejiaoquan.top:8666"></div>
          <div class="field"><label for="smsApiKey">旧版短信 API Key（可留空）</label><input id="smsApiKey" type="password" placeholder="已配置时留空保持不变"></div>
          <div class="hint">账号登录与服务器绑定只需要服务地址；API Key 仅旧版短信发送接口使用，普通玩家无需配置。</div>
          <div class="msg" id="smsMsg"></div>
          <button class="primary" onclick="saveSms()">保存配置</button>
        </div>
      </section>
    </main>

    <footer class="foot"><span>晚霜联机中继</span><span class="sep">·</span><span>管理后台</span></footer>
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
