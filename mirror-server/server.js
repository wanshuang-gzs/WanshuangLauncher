'use strict';

/**
 * 晚霜 MC 资源镜像服务（懒加载缓存代理）
 *
 * 独立于旧业务（/opt/wanshuang-sms）部署在 /opt/wanshuang-mirror，独立 systemd 单元、独立端口（默认 8668）。
 *
 * 首次请求某个资源时回源拉取（官方源优先，失败自动回退 BMCLAPI），边下边写本地磁盘缓存；
 * 后续相同请求直接命中缓存返回。支持 Range 断点续传（已缓存文件原生支持；未缓存时透传上游）。
 *
 * 路径约定（与启动器下载源映射对应）：
 *   /mc/game/version_manifest_v2.json  版本清单
 *   /v1/...                            版本 JSON / 资源索引（piston-meta）
 *   /maven/...                         libraries.minecraft.net / Forge / Fabric / NeoForge / Quilt maven
 *   /assets/<2hex>/<hash>              resources.download.minecraft.net
 *   /fabric-meta/...                   meta.fabricmc.net
 *   /quilt-meta/...                    meta.quiltmc.org
 *   /img?url=<encoded>                 资源预览图代理（Modrinth / ForgeCDN 域名白名单）
 *   /health                           健康检查
 */

const http = require('http');
const https = require('https');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const PORT = Number(process.env.WSL_MIRROR_PORT) || 8668;
const HOST = process.env.WSL_MIRROR_HOST || '0.0.0.0';
const CACHE_DIR = process.env.WSL_MIRROR_CACHE || '/opt/wanshuang-mirror/cache';
const MAX_CACHE_BYTES = (Number(process.env.WSL_MIRROR_MAX_GB) || 20) * 1024 * 1024 * 1024;
const HEADER_TIMEOUT = 15000;
const IDLE_TIMEOUT = 30000;
const MAX_REDIRECTS = 5;
const USER_AGENT = 'WanshuangMirror/1.0 (+https://github.com/wanshuang-gzs/WanshuangLauncher)';
// CurseForge API 代理：MCIM 镜像（韩国机房可访问）优先，curse.tools 兜底；结果缓存 10 分钟
const CF_UPSTREAMS = ['https://mod.mcimirror.top/curseforge/v1', 'https://api.curse.tools/v1'];
const CF_CACHE_TTL = 10 * 60 * 1000;

const httpAgent = new http.Agent({ keepAlive: true, maxSockets: 128 });
const httpsAgent = new https.Agent({ keepAlive: true, maxSockets: 128 });

const stats = {
  startedAt: Date.now(),
  hits: 0,
  misses: 0,
  bypasses: 0,
  upstreamErrors: 0,
  cacheFiles: 0,
  cacheBytes: 0,
};

function log(msg) {
  console.log(new Date().toISOString() + ' ' + msg);
}

function contentTypeFor(pathname) {
  const lower = pathname.toLowerCase();
  if (lower.endsWith('.json')) return 'application/json; charset=utf-8';
  if (lower.endsWith('.jar')) return 'application/java-archive';
  if (lower.endsWith('.zip')) return 'application/zip';
  if (lower.endsWith('.png')) return 'image/png';
  if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
  if (lower.endsWith('.txt') || lower.endsWith('.sha1') || lower.endsWith('.sha256')) return 'text/plain; charset=utf-8';
  if (lower.endsWith('.xml')) return 'application/xml; charset=utf-8';
  return 'application/octet-stream';
}

function cachePathFor(pathname) {
  const hash = crypto.createHash('sha256').update(pathname).digest('hex');
  return path.join(CACHE_DIR, hash.slice(0, 2), hash);
}

// ── 路径 → 上游候选列表 ──
function resolveUpstreams(pathname) {
  const list = [];
  if (
    pathname === '/mc/game/version_manifest_v2.json' ||
    pathname === '/mc/game/version_manifest.json' ||
    pathname.startsWith('/v1/packages/')
  ) {
    list.push('https://piston-meta.mojang.com' + pathname);
    list.push('https://bmclapi2.bangbang93.com' + pathname);
    list.push('https://launchermeta.mojang.com' + pathname);
  } else if (pathname.startsWith('/v1/objects/')) {
    // 客户端 jar / 原始对象文件在 piston-data 域名下
    list.push('https://piston-data.mojang.com' + pathname);
    list.push('https://bmclapi2.bangbang93.com' + pathname);
    list.push('https://launcher.mojang.com' + pathname);
  } else if (pathname.startsWith('/v1/')) {
    list.push('https://piston-meta.mojang.com' + pathname);
    list.push('https://bmclapi2.bangbang93.com' + pathname);
  } else if (pathname.startsWith('/assets/')) {
    list.push('https://resources.download.minecraft.net' + pathname.slice('/assets'.length));
    list.push('https://bmclapi2.bangbang93.com' + pathname);
  } else if (pathname.startsWith('/maven/')) {
    const rel = pathname.slice('/maven'.length); // 以 / 开头
    let stripped = rel;
    let kind = '';
    if (rel.startsWith('/releases/')) { stripped = rel.slice('/releases'.length); kind = 'neo'; }
    else if (rel.startsWith('/repository/release/')) { stripped = rel.slice('/repository/release'.length); kind = 'quilt'; }
    else if (rel.startsWith('/repository/snapshot/')) { stripped = rel.slice('/repository/snapshot'.length); kind = 'quilt-snapshot'; }
    let primary;
    if (kind === 'neo' || stripped.startsWith('/net/neoforged/')) {
      primary = 'https://maven.neoforged.net/releases' + stripped;
    } else if (kind === 'quilt-snapshot') {
      primary = 'https://maven.quiltmc.org/repository/snapshot' + stripped;
    } else if (kind === 'quilt' || stripped.startsWith('/org/quiltmc/')) {
      primary = 'https://maven.quiltmc.org/repository/release' + stripped;
    } else if (stripped.startsWith('/net/minecraftforge/')) {
      primary = 'https://maven.minecraftforge.net' + stripped;
    } else if (stripped.startsWith('/net/fabricmc/')) {
      primary = 'https://maven.fabricmc.net' + stripped;
    } else {
      primary = 'https://libraries.minecraft.net' + stripped;
    }
    list.push(primary);
    list.push('https://bmclapi2.bangbang93.com/maven' + rel);
  } else if (pathname.startsWith('/fabric-meta/')) {
    const rel = pathname.slice('/fabric-meta'.length);
    list.push('https://meta.fabricmc.net' + rel);
    list.push('https://bmclapi2.bangbang93.com/fabric-meta' + rel);
  } else if (pathname.startsWith('/quilt-meta/')) {
    const rel = pathname.slice('/quilt-meta'.length);
    list.push('https://meta.quiltmc.org' + rel);
    list.push('https://bmclapi2.bangbang93.com/quilt-meta' + rel);
  }
  return Array.from(new Set(list));
}

// ── 上游请求（手动跟随重定向） ──
function fetchStream(urlStr, range, redirects, cb) {
  let done = false;
  const finish = (err, out) => {
    if (done) return;
    done = true;
    cb(err, out);
  };
  let u;
  try { u = new URL(urlStr); } catch (e) { return finish(e); }
  const isHttps = u.protocol === 'https:';
  const lib = isHttps ? https : http;
  const headers = { 'User-Agent': USER_AGENT, 'Accept-Encoding': 'identity' };
  if (range) headers.Range = range;

  let headerTimer = null;
  const req = lib.request(
    {
      protocol: u.protocol,
      hostname: u.hostname,
      port: u.port || (isHttps ? 443 : 80),
      path: u.pathname + u.search,
      method: 'GET',
      headers,
      agent: isHttps ? httpsAgent : httpAgent,
    },
    (res) => {
      clearTimeout(headerTimer);
      if ([301, 302, 303, 307, 308].includes(res.statusCode) && res.headers.location && redirects > 0) {
        res.resume();
        let next;
        try { next = new URL(res.headers.location, u).toString(); } catch { return finish(new Error('bad redirect location')); }
        done = true; // 本次请求结束，交由递归调用回调
        return fetchStream(next, range, redirects - 1, cb);
      }
      res.setTimeout(IDLE_TIMEOUT, () => {
        try { res.destroy(new Error('upstream idle timeout')); } catch {}
      });
      finish(null, { req, res, finalUrl: urlStr });
    }
  );
  headerTimer = setTimeout(() => {
    try { req.destroy(new Error('upstream header timeout')); } catch {}
  }, HEADER_TIMEOUT);
  req.on('error', (err) => {
    clearTimeout(headerTimer);
    finish(err);
  });
  req.end();
}

// ── 缓存文件读取与 Range 支持 ──
function serveCachedFile(filePath, pathname, req, res, cacheState, contentTypeOverride) {
  let st;
  try { st = fs.statSync(filePath); } catch { return false; }
  if (!st.isFile()) return false;

  const headers = {
    'Content-Type': contentTypeOverride || contentTypeFor(pathname),
    'Accept-Ranges': 'bytes',
    'X-WSL-Cache': cacheState,
    'Cache-Control': 'public, max-age=3600',
  };
  const range = req.headers.range;
  if (range) {
    const m = /^bytes=(\d*)-(\d*)$/.exec(String(range).trim());
    if (!m) {
      res.writeHead(416, { ...headers, 'Content-Range': `bytes */${st.size}` });
      res.end();
      return true;
    }
    let start = m[1] === '' ? null : Number(m[1]);
    let end = m[2] === '' ? null : Number(m[2]);
    if (start === null && end === null) {
      res.writeHead(416, { ...headers, 'Content-Range': `bytes */${st.size}` });
      res.end();
      return true;
    }
    if (start === null) {
      start = Math.max(0, st.size - end);
      end = st.size - 1;
    } else if (end === null || end >= st.size) {
      end = st.size - 1;
    }
    if (start > end || start >= st.size) {
      res.writeHead(416, { ...headers, 'Content-Range': `bytes */${st.size}` });
      res.end();
      return true;
    }
    res.writeHead(206, {
      ...headers,
      'Content-Range': `bytes ${start}-${end}/${st.size}`,
      'Content-Length': end - start + 1,
    });
    if (req.method === 'HEAD') { res.end(); return true; }
    fs.createReadStream(filePath, { start, end }).pipe(res);
  } else {
    headers['Content-Length'] = st.size;
    res.writeHead(200, headers);
    if (req.method === 'HEAD') { res.end(); return true; }
    fs.createReadStream(filePath).pipe(res);
  }
  // 更新 mtime，用于 LRU 清理
  const now = new Date();
  fs.utimes(filePath, now, now, () => {});
  return true;
}

// ── 未命中：回源并写缓存 ──
function handleMiss(upstreams, pathname, cachePath, req, res) {
  const range = req.method === 'HEAD' ? undefined : req.headers.range;
  // Range 请求且未缓存：透传上游，不写入缓存（避免缓存半截文件）
  const passthrough = !!range || req.method === 'HEAD';
  const startedAt = Date.now();

  let idx = 0;
  let lastStatus = 0;

  const respondError = (code) => {
    stats.upstreamErrors++;
    if (res.headersSent) { try { res.destroy(); } catch {} return; }
    res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'X-WSL-Cache': 'MISS' });
    res.end(JSON.stringify({ ok: false, error: code === 404 ? 'not found' : 'upstream unavailable' }));
  };

  const tryNext = () => {
    if (idx >= upstreams.length || Date.now() - startedAt > 25000) {
      return respondError(lastStatus === 404 ? 404 : 502);
    }
    const target = upstreams[idx++];
    // 失败后稍作等待再重试下一个上游，避免公共镜像偶发抖动（如 Cloudflare 522）直接失败
    const retryNext = () => {
      if (idx >= upstreams.length) return tryNext();
      setTimeout(tryNext, 300);
    };
    fetchStream(target, range, MAX_REDIRECTS, (err, out) => {
      if (err) return retryNext();
      const up = out.res;
      lastStatus = up.statusCode;
      // 上游明确 404 时无需再试其它回退源，直接返回
      if (up.statusCode === 404) { up.resume(); return respondError(404); }
      const okStatus = passthrough ? (up.statusCode === 200 || up.statusCode === 206) : up.statusCode === 200;
      if (!okStatus) {
        up.resume();
        return retryNext();
      }

      const headers = {
        'Content-Type': up.headers['content-type'] || contentTypeFor(pathname),
        'Accept-Ranges': 'bytes',
        'X-WSL-Cache': passthrough ? 'BYPASS' : 'MISS',
      };
      if (up.headers['content-length']) headers['Content-Length'] = up.headers['content-length'];
      if (up.headers['content-range']) headers['Content-Range'] = up.headers['content-range'];
      if (!res.headersSent) res.writeHead(up.statusCode, headers);

      if (passthrough) {
        stats.bypasses++;
        up.on('error', () => { try { res.destroy(); } catch {} });
        res.on('close', () => { if (!res.writableEnded) { try { up.destroy(); } catch {} } });
        if (req.method === 'HEAD') { up.resume(); res.end(); return; }
        up.pipe(res);
        return;
      }

      stats.misses++;
      try { fs.mkdirSync(path.dirname(cachePath), { recursive: true }); } catch {}
      const tmp = cachePath + '.tmp-' + process.pid + '-' + Date.now() + '-' + Math.random().toString(36).slice(2, 8);
      let file = null;
      try { file = fs.createWriteStream(tmp); } catch { file = null; }

      let cleaned = false;
      const cleanupTmp = () => {
        if (cleaned) return;
        cleaned = true;
        if (file) { try { file.destroy(); } catch {} }
        fs.unlink(tmp, () => {});
      };

      if (file) {
        file.on('error', () => { cleanupTmp(); });
        file.on('finish', () => {
          fs.rename(tmp, cachePath, (err) => { if (err) fs.unlink(tmp, () => {}); });
        });
        up.pipe(file);
      }
      up.on('error', () => { cleanupTmp(); try { res.destroy(); } catch {} });
      res.on('close', () => {
        if (!res.writableEnded) { try { up.destroy(); } catch {}; cleanupTmp(); }
      });
      up.pipe(res);
    });
  };
  tryNext();
}

// ── 缓存清理（LRU）──
let sweepRunning = false;
function sweepCache() {
  if (sweepRunning) return;
  sweepRunning = true;
  const files = [];
  let total = 0;
  const walk = (dir, depth) => {
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const ent of entries) {
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) {
        if (depth < 2) walk(full, depth + 1);
      } else if (ent.isFile()) {
        let st;
        try { st = fs.statSync(full); } catch { continue; }
        // 清理超过 1 小时的残留临时文件
        if (ent.name.includes('.tmp-')) {
          if (Date.now() - st.mtimeMs > 3600 * 1000) fs.unlink(full, () => {});
          continue;
        }
        files.push({ full, size: st.size, mtime: st.mtimeMs });
        total += st.size;
      }
    }
  };
  try { fs.mkdirSync(CACHE_DIR, { recursive: true }); walk(CACHE_DIR, 0); } catch {}
  stats.cacheFiles = files.length;
  stats.cacheBytes = total;
  if (total > MAX_CACHE_BYTES) {
    files.sort((a, b) => a.mtime - b.mtime);
    const target = Math.floor(MAX_CACHE_BYTES * 0.8);
    let removed = 0;
    for (const f of files) {
      if (total <= target) break;
      try { fs.unlinkSync(f.full); total -= f.size; removed++; } catch {}
    }
    stats.cacheFiles = files.length - removed;
    stats.cacheBytes = total;
    log('cache sweep removed ' + removed + ' files, now ' + (total / 1048576).toFixed(1) + ' MB');
  }
  sweepRunning = false;
}

// ── HTTP 服务 ──
const server = http.createServer((req, res) => {
  if (req.method !== 'GET' && req.method !== 'HEAD') {
    res.writeHead(405, { 'Content-Type': 'application/json; charset=utf-8', Allow: 'GET, HEAD' });
    res.end(JSON.stringify({ ok: false, error: 'method not allowed' }));
    return;
  }
  let url;
  try { url = new URL(req.url, 'http://localhost'); } catch {
    res.writeHead(400, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({ ok: false, error: 'bad request' }));
    return;
  }
  const pathname = url.pathname;

  if (pathname === '/' || pathname === '/health' || pathname === '/api/health') {
    const body = JSON.stringify({
      ok: true,
      service: 'wanshuang-mirror',
      uptime: Math.floor((Date.now() - stats.startedAt) / 1000),
      hits: stats.hits,
      misses: stats.misses,
      bypasses: stats.bypasses,
      upstreamErrors: stats.upstreamErrors,
      cacheFiles: stats.cacheFiles,
      cacheMB: Math.round((stats.cacheBytes / 1048576) * 10) / 10,
    });
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
    res.end(req.method === 'HEAD' ? undefined : body);
    return;
  }

  let upstreams;
  let cachePath;
  let contentTypeOverride = null;
  let cacheTtlMs = 0;

  // CurseForge API 代理：/cf/... → MCIM/curse.tools（保留查询参数，缓存 10 分钟）
  if (pathname.startsWith('/cf/')) {
    const sub = pathname.slice('/cf'.length);
    let qs = url.search;
    // MCIM 的搜索接口不传排序参数时结果不按关键字相关性排序，默认按热度排序
    if (pathname === '/cf/mods/search' && !url.searchParams.has('sortField')) {
      qs += (qs ? '&' : '?') + 'sortField=2&sortOrder=desc';
    }
    upstreams = [
      CF_UPSTREAMS[0] + sub + qs,
      CF_UPSTREAMS[0] + sub + qs,
      CF_UPSTREAMS[0] + sub + qs,
      CF_UPSTREAMS[1] + sub + qs,
    ];
    cachePath = cachePathFor('/cf' + sub + qs);
    contentTypeOverride = 'application/json; charset=utf-8';
    cacheTtlMs = CF_CACHE_TTL;
  } else if (pathname === '/img') {
    // 资源预览图代理：/img?url=<原始图片地址>，仅允许 Modrinth / ForgeCDN 图片域名
    const targetRaw = url.searchParams.get('url') || '';
    let target;
    try { target = new URL(targetRaw); } catch {
      res.writeHead(400, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ ok: false, error: 'invalid url' }));
      return;
    }
    const host = target.hostname.toLowerCase();
    const allowed =
      target.protocol === 'http:' || target.protocol === 'https:'
        ? host === 'cdn.modrinth.com' || host.endsWith('.forgecdn.net') || host.endsWith('.modrinth.com')
        : false;
    if (!allowed) {
      res.writeHead(403, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ ok: false, error: 'host not allowed' }));
      return;
    }
    upstreams = [target.toString()];
    cachePath = cachePathFor('/img/' + target.toString());
    contentTypeOverride = contentTypeFor(target.pathname);
  } else {
    upstreams = resolveUpstreams(pathname);
    if (upstreams.length === 0) {
      res.writeHead(404, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ ok: false, error: 'unsupported path' }));
      return;
    }
    cachePath = cachePathFor(pathname);
  }

  const cacheFresh = () => {
    if (!cacheTtlMs) return true;
    try { return Date.now() - fs.statSync(cachePath).mtimeMs <= cacheTtlMs; } catch { return false; }
  };
  if (req.method === 'GET' && !req.headers.range) {
    if (cacheFresh() && serveCachedFile(cachePath, pathname, req, res, 'HIT', contentTypeOverride)) {
      stats.hits++;
      return;
    }
  } else {
    // Range / HEAD 且文件已缓存：直接由缓存提供
    let exists = false;
    try { exists = cacheFresh() && fs.statSync(cachePath).isFile(); } catch {}
    if (exists && serveCachedFile(cachePath, pathname, req, res, 'HIT', contentTypeOverride)) {
      stats.hits++;
      return;
    }
  }
  handleMiss(upstreams, pathname, cachePath, req, res);
});

server.keepAliveTimeout = 65000;
server.headersTimeout = 66000;

process.on('SIGTERM', () => {
  log('received SIGTERM, shutting down');
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 5000).unref();
});
process.on('uncaughtException', (err) => {
  log('uncaughtException: ' + (err && err.stack ? err.stack : err));
});

try { fs.mkdirSync(CACHE_DIR, { recursive: true }); } catch {}
sweepCache();
setInterval(sweepCache, 10 * 60 * 1000).unref();

server.listen(PORT, HOST, () => {
  log('wanshuang-mirror listening on ' + HOST + ':' + PORT + ', cache=' + CACHE_DIR);
});
