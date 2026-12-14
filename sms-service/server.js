'use strict';

/**
 * 晚霜统一账号 / 短信验证服务
 *
 * 全项目端口约定：
 * - 8666：本服务 HTTP API 主端口（各服务器的 HTTP API 统一用 8666）
 * - 6666：已废弃（浏览器不安全端口），仅保留兼容监听供旧版启动器/中继调用
 *   （调用方均为服务端 Node HTTP，不受浏览器限制；可用 WSL_SMS_NO_LEGACY=1 关闭）
 * - 中继服务器：8666 管理后台 / 6667 游戏流量 TCP
 * - 客机启动器本地代理 25565 / MC 局域网发现 UDP 4445（组播 224.0.2.60）
 */

const http = require('http');
const https = require('https');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const CONFIG_PATH = process.env.WSL_SMS_CONFIG || '/opt/wanshuang-sms/config.json';
const config = JSON.parse(fs.readFileSync(CONFIG_PATH, 'utf8'));
// 主端口 8666；config 里若还是废弃的 6666，自动迁移到 8666（6666 仍保留兼容监听）
const rawPort = Number(config.port) || 0;
const PORT = (rawPort === 6666 || rawPort === 0) ? 8666 : rawPort;
const LEGACY_PORT = 6666;
const API_KEY = String(config.apiKey || '');
const sms = config.sms || {};
const SMS_CONFIGURED = !!(sms.accessKeyId && sms.accessKeySecret && sms.signName && sms.templateCode);

if (!API_KEY) {
  console.error('config.apiKey 不能为空');
  process.exit(1);
}

function log(msg) {
  console.log(new Date().toISOString() + ' ' + msg);
}

function maskPhone(phone) {
  return phone.slice(0, 3) + '****' + phone.slice(7);
}

const DATA_DIR = process.env.WSL_SMS_DATA || path.join(path.dirname(CONFIG_PATH), 'data');
const ACCOUNTS_PATH = path.join(DATA_DIR, 'accounts.json');
const TOKEN_TTL = 30 * 24 * 60 * 60 * 1000;
const DAILY_LIMIT = Number(sms.dailyLimit) || 500;
const IP_HOURLY_LIMIT = Number(sms.ipHourlyLimit) || 10;

let store = { accounts: {}, tokens: {}, daily: { date: '', count: 0 } };

function saveStore() {
  try {
    fs.mkdirSync(DATA_DIR, { recursive: true, mode: 0o700 });
    const tmp = ACCOUNTS_PATH + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(store), { mode: 0o600 });
    fs.renameSync(tmp, ACCOUNTS_PATH);
  } catch (err) {
    log('accounts save failed: ' + err.message);
  }
}

function cleanupTokens() {
  const now = Date.now();
  let changed = false;
  for (const [hash, session] of Object.entries(store.tokens)) {
    if (!session || session.expiresAt <= now) {
      delete store.tokens[hash];
      changed = true;
    }
  }
  if (changed) saveStore();
}

function loadStore() {
  try {
    const parsed = JSON.parse(fs.readFileSync(ACCOUNTS_PATH, 'utf8'));
    store.accounts = parsed.accounts || {};
    store.tokens = parsed.tokens || {};
    store.daily = parsed.daily || { date: '', count: 0 };
  } catch (err) {
    if (err.code !== 'ENOENT') log('accounts load failed: ' + err.message);
  }
  cleanupTokens();
}

function hashToken(token) {
  return crypto.createHash('sha256').update(token).digest('hex');
}

function findAccountByPhone(phone) {
  return Object.values(store.accounts).find(a => a.phone === phone) || null;
}

function createAccount(phone) {
  const account = { id: 'acc_' + crypto.randomBytes(8).toString('hex'), phone, createdAt: Date.now(), lastLoginAt: Date.now() };
  store.accounts[account.id] = account;
  return account;
}

function issueToken(accountId) {
  const token = 'wsl_' + crypto.randomBytes(32).toString('hex');
  store.tokens[hashToken(token)] = { accountId, createdAt: Date.now(), expiresAt: Date.now() + TOKEN_TTL };
  saveStore();
  return token;
}

function accountByToken(token) {
  if (!token) return null;
  const session = store.tokens[hashToken(token)];
  if (!session || session.expiresAt <= Date.now()) return null;
  return store.accounts[session.accountId] || null;
}

function revokeToken(token) {
  if (!token) return;
  delete store.tokens[hashToken(token)];
  saveStore();
}

function bearerToken(req) {
  const match = /^Bearer\s+(.+)$/i.exec(String(req.headers['authorization'] || ''));
  return match ? match[1].trim() : '';
}

function today() {
  return new Date().toISOString().slice(0, 10);
}

function reserveDaily() {
  const day = today();
  if (store.daily.date !== day) store.daily = { date: day, count: 0 };
  if (store.daily.count >= DAILY_LIMIT) {
    const err = new Error('今日短信额度已用完');
    err.status = 429;
    throw err;
  }
  store.daily.count += 1;
  return () => {
    if (store.daily.date === day && store.daily.count > 0) {
      store.daily.count -= 1;
      saveStore();
    }
  };
}

const authSendIp = new Map();
function checkAuthSendIp(ip) {
  const now = Date.now();
  let window = authSendIp.get(ip);
  if (!window || window.reset <= now) {
    window = { count: 0, reset: now + 3600000 };
    authSendIp.set(ip, window);
  }
  window.count += 1;
  return window.count <= IP_HOURLY_LIMIT;
}

const authLoginIp = new Map();
function checkAuthLoginIp(ip) {
  const now = Date.now();
  let window = authLoginIp.get(ip);
  if (!window || window.reset <= now) {
    window = { count: 0, reset: now + 3600000 };
    authLoginIp.set(ip, window);
  }
  window.count += 1;
  return window.count <= 30;
}

// 同一手机号 60 秒内只能发送一次
const lastSent = new Map();
// 单 IP 每分钟 60 次请求
const ipWindow = new Map();

function checkIp(ip) {
  const now = Date.now();
  let w = ipWindow.get(ip);
  if (!w || w.reset <= now) {
    w = { count: 0, reset: now + 60000 };
    ipWindow.set(ip, w);
  }
  w.count += 1;
  return w.count <= 60;
}

function percentEncode(value) {
  return encodeURIComponent(String(value))
    .replace(/[!'()*]/g, c => '%' + c.charCodeAt(0).toString(16).toUpperCase())
    .replace(/%7E/g, '~');
}

function aliyunRpc(action, extra) {
  return new Promise((resolve, reject) => {
    const params = {
      AccessKeyId: sms.accessKeyId,
      Action: action,
      Format: 'JSON',
      RegionId: 'cn-hangzhou',
      SignatureMethod: 'HMAC-SHA1',
      SignatureNonce: crypto.randomUUID(),
      SignatureVersion: '1.0',
      Timestamp: new Date().toISOString().replace(/\.\d{3}Z$/, 'Z'),
      Version: '2017-05-25',
      ...extra,
    };
    const canonical = Object.keys(params).sort()
      .map(k => percentEncode(k) + '=' + percentEncode(params[k])).join('&');
    const stringToSign = 'GET&%2F&' + percentEncode(canonical);
    const signature = crypto.createHmac('sha1', sms.accessKeySecret + '&')
      .update(stringToSign).digest('base64');
    const url = 'https://dypnsapi.aliyuncs.com/?Signature=' + percentEncode(signature) + '&' + canonical;

    const req = https.get(url, { timeout: 12000 }, res => {
      let body = '';
      res.on('data', chunk => (body += chunk));
      res.on('end', () => {
        let json;
        try {
          json = JSON.parse(body);
        } catch {
          return reject(new Error('短信服务返回异常'));
        }
        if (json.Code === 'OK') return resolve(json);
        const err = new Error(json.Message || json.Code || '短信服务调用失败');
        err.aliyunCode = json.Code;
        reject(err);
      });
    });
    req.on('timeout', () => req.destroy(new Error('短信服务超时')));
    req.on('error', e => reject(new Error('短信服务网络错误: ' + e.message)));
  });
}

function sendCode(phone) {
  const prev = lastSent.get(phone);
  if (prev && Date.now() - prev < 60000) {
    const err = new Error('发送过于频繁，请稍后再试');
    err.status = 429;
    return Promise.reject(err);
  }
  lastSent.set(phone, Date.now());
  let rollback;
  try {
    rollback = reserveDaily();
  } catch (err) {
    lastSent.delete(phone);
    return Promise.reject(err);
  }
  return aliyunRpc('SendSmsVerifyCode', {
    PhoneNumber: phone,
    SignName: sms.signName,
    TemplateCode: sms.templateCode || '100001',
    TemplateParam: JSON.stringify({ code: '##code##', min: '5' }),
    CodeLength: 6,
    ValidTime: 300,
    Interval: 60,
    DuplicatePolicy: 1,
    CodeType: 1,
    CountryCode: '86',
    ReturnVerifyCode: false,
    AutoRetry: 1,
  }).then(json => {
    saveStore();
    return json;
  }, err => {
    lastSent.delete(phone);
    if (rollback) rollback();
    throw err;
  });
}

async function verifyCode(phone, code) {
  try {
    const json = await aliyunRpc('CheckSmsVerifyCode', {
      PhoneNumber: phone,
      VerifyCode: code,
      CountryCode: '86',
      CaseAuthPolicy: 1,
    });
    return !!(json.Model && json.Model.VerifyResult === 'PASS');
  } catch (err) {
    // 验证码错误或已过期属于正常核验失败，不当作接口异常
    if (err.aliyunCode === 'isv.ValidateFail' || err.message === '验证失败') return false;
    throw err;
  }
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let body = '';
    let size = 0;
    req.on('data', chunk => {
      size += chunk.length;
      if (size > 16384) {
        const err = new Error('请求体过大');
        err.status = 413;
        reject(err);
        req.destroy();
        return;
      }
      body += chunk;
    });
    req.on('end', () => {
      if (!body) return resolve({});
      try {
        resolve(JSON.parse(body));
      } catch {
        const err = new Error('JSON 格式错误');
        err.status = 400;
        reject(err);
      }
    });
    req.on('error', reject);
  });
}

function safeEqual(a, b) {
  const ba = Buffer.from(String(a));
  const bb = Buffer.from(String(b));
  if (ba.length !== bb.length) return false;
  return crypto.timingSafeEqual(ba, bb);
}

function sendJson(res, status, data) {
  const body = JSON.stringify(data);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
  });
  res.end(body);
}

async function handle(req, res) {
  const ip = req.socket.remoteAddress || '';
  if (!checkIp(ip)) return sendJson(res, 429, { ok: false, error: '请求过于频繁' });

  const url = new URL(req.url, 'http://localhost');

  if (req.method === 'GET' && url.pathname === '/api/health') {
    return sendJson(res, 200, {
      ok: true,
      service: 'wanshuang-sms',
      smsConfigured: SMS_CONFIGURED,
      accounts: Object.keys(store.accounts).length,
      uptime: Math.floor(process.uptime()),
    });
  }

  if (req.method === 'POST' && url.pathname === '/api/auth/send-code') {
    if (!SMS_CONFIGURED) return sendJson(res, 503, { ok: false, error: '短信服务未配置' });
    if (!checkAuthSendIp(ip)) return sendJson(res, 429, { ok: false, error: '请求过于频繁，请稍后再试' });
    const body = await readBody(req);
    const phone = String(body.phone || '').trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) return sendJson(res, 400, { ok: false, error: '手机号格式错误' });
    await sendCode(phone);
    log('auth send ok ' + maskPhone(phone));
    return sendJson(res, 200, { ok: true });
  }

  if (req.method === 'POST' && url.pathname === '/api/auth/login') {
    if (!SMS_CONFIGURED) return sendJson(res, 503, { ok: false, error: '短信服务未配置' });
    if (!checkAuthLoginIp(ip)) return sendJson(res, 429, { ok: false, error: '登录尝试过于频繁，请稍后再试' });
    const body = await readBody(req);
    const phone = String(body.phone || '').trim();
    const code = String(body.code || '').trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) return sendJson(res, 400, { ok: false, error: '手机号格式错误' });
    if (!/^\d{4,8}$/.test(code)) return sendJson(res, 400, { ok: false, error: '验证码格式错误' });
    const verified = await verifyCode(phone, code);
    if (!verified) return sendJson(res, 401, { ok: false, error: '验证码错误或已过期' });
    let account = findAccountByPhone(phone);
    const isNew = !account;
    if (!account) account = createAccount(phone);
    account.lastLoginAt = Date.now();
    const token = issueToken(account.id);
    saveStore();
    log('auth login ' + (isNew ? 'new ' : '') + maskPhone(phone));
    return sendJson(res, 200, {
      ok: true,
      token,
      isNew,
      account: { id: account.id, phone: account.phone, createdAt: account.createdAt },
    });
  }

  if (req.method === 'GET' && url.pathname === '/api/auth/me') {
    const account = accountByToken(bearerToken(req));
    if (!account) return sendJson(res, 401, { ok: false, error: '未登录或登录已过期' });
    return sendJson(res, 200, {
      ok: true,
      account: { id: account.id, phone: account.phone, createdAt: account.createdAt, lastLoginAt: account.lastLoginAt },
    });
  }

  if (req.method === 'POST' && url.pathname === '/api/auth/logout') {
    revokeToken(bearerToken(req));
    return sendJson(res, 200, { ok: true });
  }

  if (!safeEqual(req.headers['x-api-key'] || '', API_KEY)) {
    return sendJson(res, 401, { ok: false, error: 'unauthorized' });
  }

  if (req.method === 'POST' && url.pathname === '/api/sms/send') {
    if (!SMS_CONFIGURED) return sendJson(res, 503, { ok: false, error: '短信服务未配置' });
    const body = await readBody(req);
    const phone = String(body.phone || '').trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) return sendJson(res, 400, { ok: false, error: '手机号格式错误' });
    await sendCode(phone);
    log('send ok ' + maskPhone(phone));
    return sendJson(res, 200, { ok: true });
  }

  if (req.method === 'POST' && url.pathname === '/api/sms/verify') {
    if (!SMS_CONFIGURED) return sendJson(res, 503, { ok: false, error: '短信服务未配置' });
    const body = await readBody(req);
    const phone = String(body.phone || '').trim();
    const code = String(body.code || '').trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) return sendJson(res, 400, { ok: false, error: '手机号格式错误' });
    if (!/^\d{4,8}$/.test(code)) return sendJson(res, 400, { ok: false, error: '验证码格式错误' });
    const verified = await verifyCode(phone, code);
    log('verify ' + (verified ? 'PASS' : 'FAIL') + ' ' + maskPhone(phone));
    return sendJson(res, 200, { ok: true, verified });
  }

  return sendJson(res, 404, { ok: false, error: 'not found' });
}

loadStore();
setInterval(cleanupTokens, 60 * 60 * 1000).unref();
setInterval(() => {
  const now = Date.now();
  for (const map of [authSendIp, authLoginIp]) {
    for (const [key, window] of map) {
      if (window.reset <= now) map.delete(key);
    }
  }
}, 60 * 60 * 1000).unref();

const requestHandler = (req, res) => {
  handle(req, res).catch(err => {
    log('error ' + err.message);
    if (!res.headersSent) sendJson(res, err.status || 502, { ok: false, error: err.message });
  });
};

const server = http.createServer(requestHandler);
server.listen(PORT, '0.0.0.0', () => {
  log('wanshuang-sms listening on :' + PORT + ', smsConfigured=' + SMS_CONFIGURED);
});

// 6666 已废弃（浏览器不安全端口），仅为旧版启动器/中继保留兼容监听
if (process.env.WSL_SMS_NO_LEGACY !== '1' && PORT === 8666) {
  http.createServer(requestHandler).listen(LEGACY_PORT, '0.0.0.0', () => {
    log('legacy port :' + LEGACY_PORT + ' listening (兼容旧版调用方)');
  });
}

function shutdown() {
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 3000).unref();
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
