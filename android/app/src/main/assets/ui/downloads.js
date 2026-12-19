/* Download Center UI: native Http/DownloadCenter is the only source of progress in the app. */
(function () {
  'use strict';
  const ACTIVE = new Set(['probing', 'downloading', 'cancelling']);
  const FAILED = new Set(['error', 'cancelled']);
  const STATUS = {
    probing: '探测服务器', downloading: '正在下载', cancelling: '正在取消',
    done: '已完成', error: '下载失败', cancelled: '已取消', waiting: '等待连接',
    retrying: '重试续传'
  };
  const state = {
    tasks: new Map(), selected: null, filter: 'active', active: false,
    summary: { active: 0, done: 0, failed: 0, speed: 0 },
    refreshSeq: 0, renderQueued: false, timer: null, threads: 8
  };
  const $ = id => document.getElementById(id);
  const clamp = (n, min, max) => Math.max(min, Math.min(max, Number(n) || 0));
  const active = task => !!task && ACTIVE.has(task.status);
  const esc = value => {
    if (typeof window.escHtml === 'function') return window.escHtml(String(value == null ? '' : value));
    return String(value == null ? '' : value).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  };
  function bytes(value) {
    let n = Number(value);
    if (!Number.isFinite(n) || n < 0) return '—';
    if (n < 1024) return Math.round(n) + ' B';
    const units = ['KB', 'MB', 'GB', 'TB'];
    let i = -1;
    do { n /= 1024; i++; } while (n >= 1024 && i < units.length - 1);
    return (n >= 100 ? n.toFixed(0) : n >= 10 ? n.toFixed(1) : n.toFixed(2)) + ' ' + units[i];
  }
  function speed(value) { return Number(value) > 0 ? bytes(value) + '/s' : '0 B/s'; }
  function eta(seconds) {
    let n = Number(seconds);
    if (!Number.isFinite(n) || n < 0) return '—';
    n = Math.ceil(n);
    if (n < 60) return n + ' 秒';
    if (n < 3600) return Math.floor(n / 60) + ' 分 ' + (n % 60) + ' 秒';
    return Math.floor(n / 3600) + ' 时 ' + Math.floor((n % 3600) / 60) + ' 分';
  }
  function sortedTasks() {
    return Array.from(state.tasks.values()).sort((a, b) => (Number(b.updatedAt) || 0) - (Number(a.updatedAt) || 0));
  }
  function filteredTasks() {
    const all = sortedTasks();
    if (state.filter === 'active') return all.filter(t => active(t));
    if (state.filter === 'done') return all.filter(t => t.status === 'done');
    if (state.filter === 'failed') return all.filter(t => FAILED.has(t.status));
    return all;
  }
  function selectedTask() {
    const all = sortedTasks();
    let current = state.selected ? state.tasks.get(state.selected) : null;
    if (!current) {
      current = all.find(t => active(t)) || all[0] || null;
      state.selected = current ? current.id : null;
    }
    return current;
  }
  function nativeError(error) {
    console.warn('[downloads]', error);
    if (typeof toast === 'function') toast('下载操作失败：' + (error && error.message || error), 'error');
  }
  async function refresh() {
    if (!window.wsl || typeof window.wsl.getDownloadCenter !== 'function') return;
    const seq = ++state.refreshSeq;
    try {
      const snapshot = await window.wsl.getDownloadCenter();
      if (seq !== state.refreshSeq || !snapshot) return;
      applySnapshot(snapshot);
    } catch (error) { console.warn('[downloads] refresh failed', error); }
  }
  function applySnapshot(snapshot) {
    const incoming = Array.isArray(snapshot.tasks) ? snapshot.tasks : [];
    const seen = new Set();
    const stamp = Number(snapshot.time) || 0;
    incoming.forEach(task => {
      if (!task || !task.id) return;
      seen.add(task.id);
      const old = state.tasks.get(task.id);
      if (!old || (Number(task.updatedAt) || 0) >= (Number(old.updatedAt) || 0)) state.tasks.set(task.id, task);
    });
    // 只清理没有更新的旧记录；快照返回途中新到的任务不会被抹掉。
    Array.from(state.tasks.entries()).forEach(([id, task]) => {
      if (!seen.has(id) && (Number(task.updatedAt) || 0) < stamp) state.tasks.delete(id);
    });
    state.summary = Object.assign(state.summary, snapshot.summary || {});
    state.threads = clamp(snapshot.threads || state.threads, 1, 8);
    scheduleRender();
  }
  function upsert(task) {
    if (!task || !task.id) return;
    const old = state.tasks.get(task.id);
    if (old && (Number(task.updatedAt) || 0) < (Number(old.updatedAt) || 0)) return;
    state.tasks.set(task.id, task);
    if (!state.selected || (active(task) && !active(old))) state.selected = task.id;
    scheduleRender();
  }
  function scheduleRender() {
    if (state.renderQueued) return;
    state.renderQueued = true;
    requestAnimationFrame(() => { state.renderQueued = false; render(); });
  }
  function setText(id, value) { const el = $(id); if (el) el.textContent = value; }
  function render() {
    const all = sortedTasks();
    const summary = state.summary || {};
    const liveCount = all.filter(t => active(t)).length;
    setText('dlActiveCount', liveCount);
    setText('dlDoneCount', all.filter(t => t.status === 'done').length);
    setText('dlFailedCount', all.filter(t => FAILED.has(t.status)).length);
    setText('dlTaskTotal', all.length + ' 个任务');
    setText('dlThreadValue', state.threads);
    const range = $('dlThreadRange');
    if (range && document.activeElement !== range) range.value = state.threads;
    const badge = $('dlNavBadge');
    if (badge) { badge.hidden = liveCount === 0; badge.textContent = liveCount > 99 ? '99+' : liveCount; }

    const task = selectedTask();
    renderHero(task);
    renderSegments(task);
    renderTasks();
  }
  function renderHero(task) {
    const bar = $('dlHeroBar');
    const chip = $('dlHeroStatus');
    const action = $('dlHeroAction');
    chip.className = 'dl-status-chip';
    action.hidden = true;
    action.className = 'dl-primary-btn';
    if (!task) {
      setText('dlHeroStatus', '等待任务');
      setText('dlHeroMode', 'RANGE / AUTO');
      setText('dlHeroPercent', '—');
      setText('dlHeroPercentUnit', '%');
      setText('dlHeroName', '没有选中的下载');
      setText('dlHeroBytes', '0 B / 0 B');
      setText('dlHeroHint', '从资源中心添加任务');
      setText('dlHeroSpeed', '0 B/s');
      setText('dlHeroEta', '—');
      setText('dlHeroConnections', '0');
      bar.style.width = '0%';
      bar.parentElement.classList.remove('indeterminate');
      return;
    }
    const percent = clamp(task.percent, 0, 100);
    const isActive = active(task);
    setText('dlHeroStatus', STATUS[task.status] || task.status);
    if (isActive) chip.classList.add('live');
    if (task.status === 'done') chip.classList.add('done');
    if (FAILED.has(task.status)) chip.classList.add('error');
    setText('dlHeroMode', task.mode === 'multi' ? 'RANGE / ' + (task.threads || (task.segments || []).length) + ' STREAMS' : 'SINGLE / FALLBACK');
    setText('dlHeroPercent', task.indeterminate && isActive ? '···' : percent);
    setText('dlHeroPercentUnit', task.indeterminate && isActive ? '' : '%');
    setText('dlHeroName', task.name || '未命名文件');
    setText('dlHeroBytes', bytes(task.done) + ' / ' + (Number(task.total) > 0 ? bytes(task.total) : '未知大小'));
    setText('dlHeroHint', task.notice || (task.rangeSupported ? '服务器支持分片续传' : task.mode === 'single' ? '单连接完整下载' : '正在确认服务器能力'));
    setText('dlHeroSpeed', speed(task.speed));
    setText('dlHeroEta', isActive ? eta(task.eta) : task.status === 'done' ? '已完成' : '—');
    const connections = (task.segments || []).filter(s => s.status === 'downloading' || s.status === 'retrying').length;
    setText('dlHeroConnections', isActive ? Math.max(connections, task.status === 'probing' ? 1 : 0) : 0);
    bar.style.width = percent + '%';
    bar.parentElement.classList.toggle('indeterminate', !!task.indeterminate && isActive);
    if (isActive) {
      action.hidden = false;
      action.textContent = task.status === 'cancelling' ? '正在取消…' : '取消下载';
      action.disabled = task.status === 'cancelling';
      action.classList.add('danger');
      action.dataset.action = 'cancel';
    } else if (FAILED.has(task.status)) {
      action.hidden = false;
      action.disabled = false;
      action.textContent = '重试下载';
      action.dataset.action = 'retry';
    }
    action.dataset.id = task.id;
  }
  function renderSegments(task) {
    const box = $('dlSegmentLanes');
    const errorBox = $('dlErrorBanner');
    if (!task) {
      setText('dlSegmentSummary', '0 / 0 完成');
      box.innerHTML = '<div class="dl-empty"><span class="dl-empty-mark">⌁</span><strong>等待第一个任务</strong><p>开始下载后，这里会显示每个分片的偏移、进度与重试状态。</p></div>';
      errorBox.hidden = true;
      return;
    }
    const segments = Array.isArray(task.segments) ? task.segments : [];
    const complete = segments.filter(s => s.status === 'done').length;
    setText('dlSegmentSummary', complete + ' / ' + segments.length + ' 完成');
    if (!segments.length) {
      box.innerHTML = '<div class="dl-empty"><strong>正在探测文件大小与 Range 支持</strong><p>探测成功后自动建立分片车道；不支持时分回退为单连接。</p></div>';
    } else {
      box.innerHTML = segments.map(segment => {
        const percent = clamp(segment.percent, 0, 100);
        const id = String(Number(segment.index) + 1).padStart(2, '0');
        const size = Number(segment.size) > 0 ? bytes(segment.size) : '未知长度';
        return '<div class="dl-lane" data-status="' + esc(segment.status) + '">' +
          '<div class="dl-lane-id"><strong>CHUNK ' + id + '</strong><span>' + esc(STATUS[segment.status] || segment.status) + '</span></div>' +
          '<div class="dl-lane-main"><div class="dl-lane-track"><div class="dl-lane-fill" style="width:' + percent + '%"></div></div>' +
          '<div class="dl-lane-meta dl-mono"><span>' + bytes(segment.start) + ' → ' + bytes(segment.end) + '</span><span>' + size + '</span></div></div>' +
          '<div class="dl-lane-result"><strong>' + percent + '%</strong><span class="dl-mono">' + (active(task) ? speed(segment.speed) : STATUS[segment.status] || '') + '</span></div></div>';
      }).join('');
    }
    const showError = !!task.error && (FAILED.has(task.status) || task.status === 'downloading');
    errorBox.hidden = !showError;
    errorBox.textContent = showError ? (FAILED.has(task.status) ? '失败原因：' : '正在自动恢复：') + task.error : '';
  }
  function renderTasks() {
    const list = filteredTasks();
    const box = $('dlTaskList');
    if (!list.length) {
      const copy = state.filter === 'active' ? ['当前没有进行中的任务', '新的下载会自动出现在这里。'] :
        state.filter === 'failed' ? ['没有需要处理的失败任务', '网络错误和已取消的任务会保留在这里。'] :
        state.filter === 'done' ? ['还没有已完成记录', '完整写入并校验长度后才会标记完成。'] : ['暂无下载记录', '可前往资源中心选择整合包或模组。'];
      box.innerHTML = '<div class="dl-empty"><strong>' + copy[0] + '</strong><p>' + copy[1] + '</p></div>';
      return;
    }
    box.innerHTML = list.map(task => {
      const percent = clamp(task.percent, 0, 100);
      const selected = task.id === state.selected ? ' selected' : '';
      const mode = task.mode === 'multi' ? (task.segments || []).length + ' 分片' : task.mode === 'single' ? '单连接' : '自动';
      let actions = '';
      if (active(task)) actions = '<button class="dl-task-action" data-action="cancel" data-id="' + esc(task.id) + '">取消</button>';
      if (FAILED.has(task.status)) actions = '<button class="dl-task-action" data-action="retry" data-id="' + esc(task.id) + '">重试</button>';
      return '<article class="dl-task' + selected + '" data-id="' + esc(task.id) + '" data-status="' + esc(task.status) + '" tabindex="0">' +
        '<div class="dl-task-head"><span class="dl-task-state"></span><span class="dl-task-name" title="' + esc(task.name) + '">' + esc(task.name) + '</span><span class="dl-task-percent dl-mono">' + (task.indeterminate && active(task) ? '···' : percent + '%') + '</span></div>' +
        '<div class="dl-task-track"><div style="width:' + percent + '%"></div></div>' +
        '<div class="dl-task-meta"><span>' + esc(STATUS[task.status] || task.status) + ' · ' + mode + '</span><span class="dl-mono">' + (active(task) ? speed(task.speed) : bytes(task.total)) + '</span></div>' +
        (task.error && FAILED.has(task.status) ? '<div class="dl-task-error">' + esc(task.error) + '</div>' : '') +
        (actions ? '<div class="dl-task-actions">' + actions + '</div>' : '') + '</article>';
    }).join('');
  }
  async function perform(action, id) {
    if (!id) return;
    try {
      let ok = false;
      if (action === 'cancel') {
        ok = await window.wsl.cancelDownload(id);
        if (ok && typeof toast === 'function') toast('正在取消，已断开该任务的连接');
      } else if (action === 'retry') {
        ok = await window.wsl.retryDownload(id);
        if (ok) {
          state.tasks.delete(id);
          state.selected = null;
          if (typeof toast === 'function') toast('已重新加入下载队列');
          setTimeout(refresh, 120);
        }
      }
      if (!ok) return;
      scheduleRender();
    } catch (error) { nativeError(error); }
  }
  function setActive(value) {
    state.active = !!value;
    if (state.timer) { clearInterval(state.timer); state.timer = null; }
    if (state.active) {
      refresh();
      state.timer = setInterval(refresh, 2500);
    }
  }
  function bind() {
    document.querySelectorAll('.dl-filter-tabs button').forEach(button => {
      button.addEventListener('click', () => {
        state.filter = button.dataset.filter;
        document.querySelectorAll('.dl-filter-tabs button').forEach(b => b.classList.toggle('active', b === button));
        renderTasks();
      });
    });
    $('dlTaskList').addEventListener('click', event => {
      const action = event.target.closest('button[data-action]');
      if (action) {
        event.stopPropagation();
        action.disabled = true;
        perform(action.dataset.action, action.dataset.id).finally(() => { action.disabled = false; });
        return;
      }
      const card = event.target.closest('.dl-task[data-id]');
      if (card) { state.selected = card.dataset.id; scheduleRender(); }
    });
    $('dlTaskList').addEventListener('keydown', event => {
      if (event.key !== 'Enter' && event.key !== ' ') return;
      const card = event.target.closest('.dl-task[data-id]');
      if (card) { event.preventDefault(); state.selected = card.dataset.id; scheduleRender(); }
    });
    $('dlHeroAction').addEventListener('click', event => {
      const button = event.currentTarget;
      button.disabled = true;
      perform(button.dataset.action, button.dataset.id).finally(() => { button.disabled = false; });
    });
    $('dlClearDone').addEventListener('click', async () => {
      try {
        const count = await window.wsl.clearFinishedDownloads();
        if (typeof toast === 'function') toast('已清理 ' + count + ' 条已结束记录');
        await refresh();
      } catch (error) { nativeError(error); }
    });
    $('dlGoResources').addEventListener('click', () => switchPage('resources'));
    $('dlThreadRange').addEventListener('change', async event => {
      const value = clamp(event.target.value, 1, 8);
      try {
        const snapshot = await window.wsl.setDownloadThreads(value);
        state.threads = value;
        setText('dlThreadValue', value);
        if (snapshot) applySnapshot(snapshot);
        setText('dlTuneNote', value === 1 ? '已设为单连接。适合不稳定或拒绝 Range 的服务器。' : '已设为 ' + value + ' 线程，对新任务生效；服务器不支持 Range 时仍回退单连接。');
        if (typeof toast === 'function') toast('下载线程已设为 ' + value);
      } catch (error) { nativeError(error); refresh(); }
    });
    window.addEventListener('focus', () => { if (state.active) refresh(); });
    if (window.wsl && typeof window.wsl.onDownloadCenter === 'function') window.wsl.onDownloadCenter(upsert);
    refresh();
  }
  window.wslDownloadUI = { setActive, refresh, upsert };
  bind();
})();
