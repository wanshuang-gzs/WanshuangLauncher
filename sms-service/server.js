'use strict';

const http = require('http');
const https = require('https');
const crypto = require('crypto');
const fs = require('fs');

const CONFIG_PATH = process.env.WSL_SMS_CONFIG || '/opt/wanshuang-sms/config.json';
const config = JSON.parse(fs.readFileSync(CONFIG_PATH, 'utf8'));
const PORT = Number(config.port) || 6666;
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
  }).catch(err => {
    lastSent.delete(phone);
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
      uptime: Math.floor(process.uptime()),
    });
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

const server = http.createServer((req, res) => {
  handle(req, res).catch(err => {
    log('error ' + err.message);
    if (!res.headersSent) sendJson(res, err.status || 502, { ok: false, error: err.message });
  });
});

server.listen(PORT, '0.0.0.0', () => {
  log('wanshuang-sms listening on :' + PORT + ', smsConfigured=' + SMS_CONFIGURED);
});

function shutdown() {
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 3000).unref();
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
