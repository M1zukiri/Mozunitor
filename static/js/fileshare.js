// 1.3 文件共享窗口：本机共享目录管理、盘符挂载、远端共享列表与同步任务。
// 状态读 /api/fileshare/state；写操作走 /api/fileshare/share|mount|unmount|sync（Cookie + CSRF，与 mesh 同一套）。
// 窗口打开时 5 秒轮询，关闭即停；两个内联表单都在轮询重绘的容器之外，填到一半不会被刷掉。
import { esc } from './format.js';
import { authFetch, isReadOnly } from './api.js';
import { askConfirm, toast } from './modal.js';
import { DATA } from './state.js';

const POLL_MS = 5000;
const RO_HINT = '只读会话：重新以管理员身份登录后可操作';
const DEFAULT_LETTER = 'Z';
const SYNC_MODE_LABEL = { both: '双向', pull: '只拉取' };

let STATE = null;       // 最近一次 /api/fileshare/state 的响应
let READ_ERROR = '';    // 最近一次读取失败原因（原样显示，后端错误不改写）
let MOUNT_ERROR = '';   // 最近一次挂载/卸载失败原因
let SYNC_TARGET = null; // 发起同步任务的远端共享 {peer_id,peer_name,share_id,share_name}
let POLL = null;
let BOUND = false;

const $ = (s) => document.querySelector(s);

function box() { return $('#fileshare'); }

export function fileshareOpen() {
  const el = box();
  return !!el && !el.classList.contains('hidden');
}

function roAttr() {
  return isReadOnly() ? ` disabled title="${RO_HINT}"` : '';
}

/* 秒级时间戳 → 「多久以前」；last_ok_at 由后端给 epoch 秒。 */
function ago(ts) {
  const n = Number(ts);
  if (!n) return '';
  const s = Math.max(0, Math.round(Date.now() / 1000 - n));
  if (s < 60) return `${s} 秒前`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} 分钟前`;
  const h = Math.floor(m / 60);
  return h < 24 ? `${h} 小时前` : `${Math.floor(h / 24)} 天前`;
}

function accessBadge(access) {
  const readOnly = access !== 'write';
  return `<span class="badge badge--${readOnly ? 'info' : 'ok'}">${readOnly ? '只读' : '读写'}</span>`;
}

/* ---------------------------------------------------------------- 渲染 */

function unavailableHTML() {
  if (READ_ERROR) return `<div class="empty fs-unavailable">文件共享接口不可用：${esc(READ_ERROR)}</div>`;
  if (!STATE) return '<div class="empty">载入中…</div>';
  return '';
}

function limitHint() {
  const limit = (STATE && STATE.limit) || null;
  if (!limit || limit.unlocked) return '';
  const mb = limit.limit ? Math.round(limit.limit / (1024 * 1024)) : 50;
  return `<p class="hint">映射盘单文件上限 ${mb} MB；需要更大文件时到 设置 → 文件共享
    解锁（需管理员授权）。</p>`;
}

function statusHTML() {
  if (!STATE && READ_ERROR) {
    return '<div class="fs-status-row"><span class="badge badge--warning">状态不可用</span></div>';
  }
  const mount = (STATE && STATE.mount) || {};
  const letter = String(mount.letter || DEFAULT_LETTER).replace(/:$/, '');
  const err = MOUNT_ERROR || mount.error || '';
  const errHtml = `<p class="fs-err" id="fs-mount-error">${esc(err)}</p>`;
  if (mount.mounted) {
    return '<div class="fs-status-row"><span class="badge badge--ok" id="fs-mount-state">'
      + `已挂载 ${esc(letter)}:</span>`
      + '<span class="hint">资源管理器里的该盘符列出每台在线设备的共享目录。</span>'
      + `<button type="button" class="btn btn-sm" data-fs-unmount="1"${roAttr()}>卸载</button>`
      + '</div>' + limitHint() + errHtml;
  }
  return '<div class="fs-status-row"><span class="badge" id="fs-mount-state">未挂载</span>'
    + `<label class="fs-letter">挂载盘符 <input id="fs-letter" type="text" maxlength="1"
         value="${esc(letter)}" spellcheck="false" autocapitalize="off"${roAttr()}></label>`
    + `<button type="button" class="btn btn-sm" data-fs-mount="1"${roAttr()}>挂载</button>`
    + '<span class="hint">挂载后资源管理器出现该盘符；不需要时随时卸载。</span>'
    + '</div>' + limitHint() + errHtml;
}

function sharesHTML() {
  const un = unavailableHTML();
  if (un) return un;
  const shares = STATE.shares || [];
  if (!shares.length) return '<div class="empty">还没有共享目录</div>';
  return shares.map((s) => `<div class="fs-share" data-fs-share="${esc(s.id)}">
      <div class="fs-share-main">
        <div class="fs-share-title"><strong>${esc(s.name)}</strong>${accessBadge(s.access)}`
    + (s.enabled === false
      ? '<span class="badge badge--warning">已停用</span>'
      : '<span class="badge badge--ok">已启用</span>')
    + (s.error ? '<span class="badge badge--blocked">异常</span>' : '')
    + `</div>
        <div class="fs-path" title="${esc(s.path)}">${esc(s.path)}</div>`
    + (s.error ? `<div class="fs-share-err">${esc(s.error)}</div>` : '')
    + `</div>
      <button type="button" class="btn btn-sm danger" data-fs-remove="${esc(s.id)}"
        data-fs-name="${esc(s.name)}"${roAttr()}>删除</button>
    </div>`).join('');
}

function peersHTML() {
  const un = unavailableHTML();
  if (un) return un;
  const peers = STATE.peers || [];
  if (!peers.length) {
    const mesh = (DATA && DATA.mesh) || {};
    const reason = mesh.account === false
      ? '还没有节点账号：先在「设置 → 账号与节点」创建账号，两台设备用同一用户名与口令。'
      : '没有可用的设备：确认对端在线、网络入口已开启，并在设置里连接过节点。';
    return `<div class="empty">${esc(reason)}</div>`;
  }
  return peers.map((p) => {
    const online = !!p.online;
    const lastOk = p.last_ok_at ? `最后成功 ${ago(p.last_ok_at)}` : '从未成功';
    const meta = online ? '在线' : `不可达 · ${lastOk}`;
    const support = p.fileshare === false;
    const shares = p.shares || [];
    const list = shares.length
      ? shares.map((s) => `<div class="fs-remote-share">`
        + `<span class="fs-remote-name" title="${esc(s.name)}">${esc(s.name)}</span>`
        + `${accessBadge(s.access)}`
        + `<button type="button" class="btn btn-sm fs-remote-sync" data-fs-sync-open="1"`
        + ` data-peer-id="${esc(p.id)}" data-peer-name="${esc(p.name || p.id)}"`
        + ` data-share-id="${esc(s.id)}" data-share-name="${esc(s.name)}"`
        + `${roAttr()}>同步…</button>`
        + `</div>`).join('')
      : '<div class="empty">该设备还没有共享目录</div>';
    const body = support
      ? '<div class="empty">该设备不支持文件共享（1.2 旧节点，只放行服务隧道）。</div>'
      : `<details class="fs-remote-shares"${online ? ' open' : ''}>`
        + `<summary>共享目录 ${shares.length}</summary>${list}</details>`;
    return `<div class="fs-device${online ? '' : ' off'}" data-fs-peer="${esc(p.id)}">
        <div class="fs-device-head">
          <span class="fs-dot" data-state="${online ? 'on' : 'off'}" title="${esc(meta)}"></span>
          <strong class="fs-device-name">${esc(p.name || p.id)}</strong>`
      + (support ? '<span class="badge">不支持</span>' : '')
      + `<span class="fs-device-meta">${esc(meta)}</span>
        </div>${body}</div>`;
  }).join('');
}

/* ---------------------------------------------------------------- 同步任务 */

function syncTasks() {
  const sync = (STATE && STATE.sync) || null;
  return Array.isArray(sync && sync.tasks) ? sync.tasks : [];
}

/* 同步进度里的字节数常小于 1 MB：按 B/KB/MB/GB 逐级显示，不四舍五入成 0 MB。 */
function fmtSize(v) {
  const n = Number(v || 0);
  if (!Number.isFinite(n) || n <= 0) return '0 B';
  if (n < 1024) return `${Math.round(n)} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`;
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`;
}

function syncProgressHTML(t) {
  const pr = (t && t.progress) || {};
  const done = Number(pr.done || 0);
  const total = Number(pr.total || 0);
  const bits = [`${done}/${total} 文件`];
  if (pr.bytes) bits.push(fmtSize(pr.bytes));
  if (pr.speed_bps) bits.push(`${fmtSize(pr.speed_bps)}/s`);
  const text = bits.join(' · ');
  if (!pr.running) return `<div class="fs-task-progress-text">${esc(text)}</div>`;
  const pct = total > 0 ? Math.max(0, Math.min(100, Math.round(done / total * 100))) : 0;
  return `<div class="fs-progress" title="${esc(text)}"><span style="width:${pct}%"></span></div>`
    + `<div class="fs-task-progress-text">${esc(text)}${pr.phase ? ' · ' + esc(pr.phase) : ''}</div>`;
}

function syncStatsHTML(t) {
  const st = (t && t.stats) || {};
  const bits = [];
  if (st.files != null) bits.push(`文件 ${esc(st.files)}`);
  if (st.bytes_in != null || st.bytes_out != null) {
    bits.push(`↓ ${fmtSize(st.bytes_in)} ↑ ${fmtSize(st.bytes_out)}`);
  }
  if (st.conflicts) bits.push(`冲突 ${esc(st.conflicts)}`);
  if (st.deletes) bits.push(`删除 ${esc(st.deletes)}`);
  return bits.length ? `<div class="fs-task-stats">${bits.join(' · ')}</div>` : '';
}

function syncTaskHTML(t) {
  const id = String(t.id || '');
  const running = !!(t.progress && t.progress.running);
  const err = String(t.error || '');
  const paused = t.enabled === false;
  const state = err
    ? `<div class="fs-task-state bad">错误：${esc(err)}</div>`
    : running
      ? '<div class="fs-task-state run">运行中</div>'
      : `<div class="fs-task-state">空闲${t.last_ok ? ' · 最近成功 ' +
        esc(ago(t.last_ok)) : ''}</div>`;
  const mode = SYNC_MODE_LABEL[t.mode] || t.mode || '双向';
  const target = [t.peer_name || t.peer_id || '', t.share_name || '']
    .filter(Boolean).join(' · ');
  const actions = '<div class="fs-task-actions">'
    + `<button type="button" class="btn btn-sm" data-fs-sync-run="${esc(id)}"${roAttr()}>立即同步</button>`
    + `<button type="button" class="btn btn-sm" data-fs-sync-toggle="${esc(id)}"`
    + ` data-enable="${paused ? '1' : '0'}"${roAttr()}>${paused ? '继续' : '暂停'}</button>`
    + `<button type="button" class="btn btn-sm danger" data-fs-sync-remove="${esc(id)}"`
    + ` data-name="${esc(t.name || id)}"${roAttr()}>删除</button>`
    + '</div>';
  return `<div class="fs-task${err ? ' bad' : ''}" data-fs-task="${esc(id)}"`
    + ` data-state="${running ? 'run' : err ? 'error' : 'idle'}">
      <div class="fs-task-main">
        <div class="fs-task-title"><strong>${esc(t.name || id)}</strong>`
    + `<span class="badge badge--${t.mode === 'pull' ? 'warning' : 'info'}">${esc(mode)}</span>`
    + (paused ? '<span class="badge">已暂停</span>' : '')
    + `</div>
        <div class="fs-path" title="${esc(t.local_path || '')}">${esc(t.local_path || '')}</div>`
    + `<div class="fs-task-meta" title="${esc(target)}">${esc(target || '对端 · 共享未知')}</div>`
    + state + syncProgressHTML(t) + syncStatsHTML(t)
    + `</div>${actions}</div>`;
}

function syncTasksHTML() {
  const un = unavailableHTML();
  if (un) return un;
  const tasks = syncTasks();
  if (!tasks.length) {
    const backendHint = STATE && !('sync' in STATE)
      ? '<div class="noterow">当前后端未提供同步状态（需要 1.3 阶段二后端）。</div>'
      : '';
    return '<div class="empty">还没有同步任务：在右侧设备卡片展开远端共享目录，点「同步…」新建。</div>'
      + backendHint;
  }
  return tasks.map(syncTaskHTML).join('');
}

function syncFormHTML() {
  const t = SYNC_TARGET || {};
  const title = `${t.peer_name || '对端'} · ${t.share_name || '共享'}`;
  return `<div class="fs-sync-form-box">
      <div class="fs-sync-target">目标：<strong>${esc(title)}</strong></div>
      <label class="fs-field"><span class="fs-field-label">名称</span>
        <input id="fs-sync-name" type="text" spellcheck="false" value="${esc(title)}"></label>
      <label class="fs-field"><span class="fs-field-label">本地目录</span>
        <div class="fs-path-row"><input id="fs-sync-path" type="text" spellcheck="false"
          placeholder="D:\\Docs"><button type="button" class="btn btn-sm" id="fs-sync-browse">浏览…</button></div>
      </label>
      <label class="fs-field"><span class="fs-field-label">模式</span>
        <select id="fs-sync-mode">
          <option value="both">双向</option>
          <option value="pull">只拉取</option>
        </select></label>
      <p class="fs-msg" id="fs-sync-msg" role="status"></p>
      <div class="fs-form-actions">
        <button type="button" class="btn btn-sm" id="fs-sync-cancel">取消</button>
        <button type="button" class="btn btn-sm btn-primary" id="fs-sync-save"${roAttr()}>创建同步任务</button>
      </div>
    </div>`;
}

function openSyncForm(target) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  SYNC_TARGET = target || null;
  const form = $('#fs-sync-form');
  if (!form) return;
  form.innerHTML = syncFormHTML();
  form.hidden = false;
  const name = $('#fs-sync-name');
  if (name) {
    name.focus();
    if (name.select) name.select();
  }
}

function closeSyncForm() {
  const form = $('#fs-sync-form');
  if (!form) return;
  form.hidden = true;
  form.innerHTML = '';
  SYNC_TARGET = null;
}

function setSyncMsg(text, tone) {
  const el = $('#fs-sync-msg');
  if (!el) return;
  el.textContent = text || '';
  el.dataset.tone = tone || '';
}

async function saveSync(btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const t = SYNC_TARGET || {};
  const name = String(($('#fs-sync-name') || {}).value || '').trim();
  const local = String(($('#fs-sync-path') || {}).value || '').trim();
  const mode = String(($('#fs-sync-mode') || {}).value || 'both');
  if (!t.peer_id || !t.share_id) {
    return setSyncMsg('缺少目标设备或共享，请重新从远端共享目录发起', 'bad');
  }
  if (!name) return setSyncMsg('请填任务名称', 'bad');
  if (!local) return setSyncMsg('请选择或填写本地目录', 'bad');
  if (!isAbsolutePath(local)) return setSyncMsg('本地目录需要绝对路径，例如 D:\\Docs', 'bad');
  if (btn) btn.disabled = true;
  setSyncMsg('');
  try {
    const d = await postJSON('/api/fileshare/sync', {
      op: 'add', name, local_path: local, mode,
      peer_id: t.peer_id, peer_name: t.peer_name || '',
      share_id: t.share_id, share_name: t.share_name || '',
      remote_path: '',
    });
    if (Array.isArray(d.tasks)) STATE = Object.assign({}, STATE, { sync: { tasks: d.tasks } });
    toast(`已创建同步任务 ${name}`, 'ok');
    closeSyncForm();
    await refresh();
  } catch (e) {
    setSyncMsg(`创建失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

async function syncOp(op, id, extra, btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  if (btn) btn.disabled = true;
  try {
    const d = await postJSON('/api/fileshare/sync', Object.assign({ op, id }, extra || {}));
    if (Array.isArray(d.tasks)) STATE = Object.assign({}, STATE, { sync: { tasks: d.tasks } });
    await refresh();
  } catch (e) {
    toast(`同步操作失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

function runSync(id, btn) { return syncOp('run', id, {}, btn); }

function toggleSync(id, enabled, btn) { return syncOp('update', id, { enabled }, btn); }

async function removeSync(id, name, btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const ok = await askConfirm({
    title: `删除同步任务「${name}」？`,
    message: '只删除同步任务，不会删除任何一端的文件。',
    code: 'FILESHARE_SYNC_REMOVE',
    badge: '同步',
    detail: '已同步的文件保持现状。',
    ok: '删除',
    danger: true,
  });
  if (!ok) return;
  return syncOp('remove', id, {}, btn);
}

function formHTML() {
  return `<div class="fs-form-fields">
      <label class="fs-field"><span class="fs-field-label">名称</span>
        <input id="fs-name" type="text" spellcheck="false" placeholder="例如 文档"></label>
      <label class="fs-field"><span class="fs-field-label">路径</span>
        <div class="fs-path-row"><input id="fs-path" type="text" spellcheck="false"
          placeholder="D:\\Docs"><button type="button" class="btn btn-sm" id="fs-browse">浏览…</button></div>
      </label>
      <label class="fs-field"><span class="fs-field-label">权限</span>
        <select id="fs-access">
          <option value="read">只读</option>
          <option value="write">读写</option>
        </select></label>
      <p class="fs-msg" id="fs-form-msg" role="status"></p>
      <div class="fs-form-actions">
        <button type="button" class="btn btn-sm" id="fs-cancel">取消</button>
        <button type="button" class="btn btn-sm btn-primary" id="fs-save"${roAttr()}>保存</button>
      </div>
    </div>`;
}

function skeletonHTML() {
  const roNote = isReadOnly()
    ? `<p class="warnrow bad fs-ro" id="fs-ro">只读会话：挂载 / 卸载 / 添加 / 删除 / 同步已禁用；用用户名 + 口令重新登录可恢复。</p>`
    : '<p class="warnrow bad fs-ro hidden" id="fs-ro"></p>';
  return roNote
    + '<div id="fs-status"></div>'
    + '<div class="fs-cols">'
    + '<section class="fs-col">'
    + '<div class="fs-col-head"><h3>本机共享</h3><span class="count" id="fs-share-count"></span></div>'
    + '<div class="fs-list" id="fs-shares"></div>'
    + '<div class="fs-add">'
    + `<button type="button" class="btn btn-sm" id="fs-add-toggle"${roAttr()}>＋ 添加共享目录</button>`
    + '<div id="fs-form" hidden>' + formHTML() + '</div>'
    + '</div></section>'
    + '<section class="fs-col">'
    + '<div class="fs-col-head"><h3>设备与共享</h3><span class="count" id="fs-peer-count"></span></div>'
    + '<div class="fs-list" id="fs-peers"></div>'
    + '</section></div>'
    + '<section class="fs-sync" id="fs-sync">'
    + '<div class="fs-col-head"><h3>同步任务</h3><span class="count" id="fs-sync-count"></span></div>'
    + '<div class="fs-sync-list" id="fs-sync-list"></div>'
    + '<div id="fs-sync-form" hidden></div>'
    + '</section>';
}

/* 只重绘数据区：添加表单与用户输入不在替换范围内，轮询不会打断填写。 */
function paint() {
  const status = $('#fs-status');
  const typed = ($('#fs-letter') || {}).value;
  if (status) status.innerHTML = statusHTML();
  const letter = $('#fs-letter');
  if (letter && typed) letter.value = typed;
  const shares = $('#fs-shares');
  if (shares) shares.innerHTML = sharesHTML();
  const peers = $('#fs-peers');
  if (peers) peers.innerHTML = peersHTML();
  const sc = $('#fs-share-count');
  if (sc) sc.textContent = String(((STATE && STATE.shares) || []).length);
  const pc = $('#fs-peer-count');
  if (pc) pc.textContent = String(((STATE && STATE.peers) || []).length);
  const syncList = $('#fs-sync-list');
  if (syncList) syncList.innerHTML = syncTasksHTML();
  const syncCount = $('#fs-sync-count');
  if (syncCount) syncCount.textContent = String(syncTasks().length);
  const ro = $('#fs-ro');
  if (ro) ro.classList.toggle('hidden', !isReadOnly());
}

function setFormMsg(text, tone) {
  const el = $('#fs-form-msg');
  if (!el) return;
  el.textContent = text || '';
  el.dataset.tone = tone || '';
}

/* ---------------------------------------------------------------- 数据 */

async function refresh() {
  if (!fileshareOpen()) return;
  try {
    const r = await authFetch('/api/fileshare/state', { cache: 'no-store' });
    const d = await r.json().catch(() => ({}));
    if (!r.ok || d.ok === false) {
      READ_ERROR = r.status === 404
        ? '后端没有 /api/fileshare/* 路由（需要 1.3 后端）'
        : (d.error || `HTTP ${r.status}`);
      paint();
      return;
    }
    READ_ERROR = d.error ? String(d.error) : '';
    STATE = d;
    if (STATE.mount && STATE.mount.error) MOUNT_ERROR = '';
    paint();
  } catch (e) {
    READ_ERROR = `读取失败：${e}`;
    paint();
  }
}

async function postJSON(url, body) {
  const r = await authFetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body || {}),
  });
  const d = await r.json().catch(() => ({}));
  if (!r.ok || d.ok === false) throw new Error(d.error || `HTTP ${r.status}`);
  return d;
}

/* 绝对路径轻校验：盘符（D:\）、UNC（\\nas\share）、POSIX（/）都放过；后端仍会再校验。 */
function isAbsolutePath(p) {
  return /^[A-Za-z]:[\\/]/.test(p) || /^\\\\[^\\]+\\/.test(p) || /^\//.test(p);
}

function formError(name, path) {
  if (!name) return '请填共享名称';
  if (name.length > 64) return '共享名称最多 64 个字符';
  if (!path) return '请填目录的绝对路径';
  if (!isAbsolutePath(path)) return '路径需要是绝对路径，例如 D:\\Docs 或 \\\\nas\\share';
  return '';
}

/* ---------------------------------------------------------------- 写操作 */

function openForm() {
  const form = $('#fs-form');
  if (!form) return;
  form.hidden = false;
  const name = $('#fs-name');
  if (name) name.focus();
}

function closeForm(reset) {
  const form = $('#fs-form');
  if (!form) return;
  form.hidden = true;
  if (!reset) return;
  ['#fs-name', '#fs-path'].forEach((sel) => {
    const el = $(sel);
    if (el) el.value = '';
  });
  const acc = $('#fs-access');
  if (acc) acc.value = 'read';
  setFormMsg('');
}

/* 原生目录选择：壳里走 pywebview.choose_folder()，浏览器里回退纯文本框并提示。 */
async function pickFolder(inputSel, msgSetter) {
  const input = $(inputSel);
  const api = window.pywebview && window.pywebview.api;
  const picker = api && api.choose_folder;
  if (!picker) {
    msgSetter('当前环境不支持系统目录选择（浏览器访问），请直接输入绝对路径', 'warn');
    return;
  }
  try {
    const picked = await picker.call(api);
    if (picked && input) {
      input.value = String(picked);
      input.focus();
    }
  } catch (e) {
    msgSetter(`目录选择失败：${e}`, 'bad');
  }
}

function browse() { return pickFolder('#fs-path', setFormMsg); }

function browseSync() { return pickFolder('#fs-sync-path', setSyncMsg); }

async function mount(btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const raw = String(($('#fs-letter') || {}).value || DEFAULT_LETTER).trim().replace(/:$/, '');
  if (!/^[A-Za-z]$/.test(raw)) {
    MOUNT_ERROR = '盘符只能是单个字母，例如 Z';
    paint();
    return;
  }
  const letter = raw.toUpperCase();
  MOUNT_ERROR = '';
  if (btn) btn.disabled = true;
  try {
    const d = await postJSON('/api/fileshare/mount', { letter });
    if (d.mount) STATE = Object.assign({}, STATE, { mount: d.mount });
    toast(`已挂载 ${letter}:`, 'ok');
    await refresh();
  } catch (e) {
    MOUNT_ERROR = `挂载失败：${e}`;
    paint();
    if (btn) btn.disabled = false;
  }
}

async function unmount(btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  MOUNT_ERROR = '';
  if (btn) btn.disabled = true;
  try {
    const d = await postJSON('/api/fileshare/unmount', {});
    if (d.mount) STATE = Object.assign({}, STATE, { mount: d.mount });
    toast('盘符已卸载', 'ok');
    await refresh();
  } catch (e) {
    MOUNT_ERROR = `卸载失败：${e}`;
    paint();
    if (btn) btn.disabled = false;
  }
}

async function saveShare(btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const name = String(($('#fs-name') || {}).value || '').trim();
  const path = String(($('#fs-path') || {}).value || '').trim();
  const access = String(($('#fs-access') || {}).value || 'read');
  const bad = formError(name, path);
  if (bad) return setFormMsg(bad, 'bad');
  if (btn) btn.disabled = true;
  setFormMsg('');
  try {
    const d = await postJSON('/api/fileshare/share', { op: 'add', name, path, access });
    if (Array.isArray(d.shares)) STATE = Object.assign({}, STATE, { shares: d.shares });
    toast(`已添加共享目录 ${name}`, 'ok');
    closeForm(true);
    await refresh();
  } catch (e) {
    setFormMsg(`保存失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

async function removeShare(id, name, btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const ok = await askConfirm({
    title: `删除共享「${name}」？`,
    message: '只删除面板里的共享声明，目录里的文件不受影响。',
    code: 'FILESHARE_REMOVE',
    badge: '共享',
    detail: '删除后其他设备看不到该目录。',
    ok: '删除',
    danger: true,
  });
  if (!ok) return;
  if (btn) btn.disabled = true;
  try {
    const d = await postJSON('/api/fileshare/share', { op: 'remove', id });
    if (Array.isArray(d.shares)) STATE = Object.assign({}, STATE, { shares: d.shares });
    toast('共享目录已删除', 'ok');
    await refresh();
  } catch (e) {
    toast(`删除失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

/* ---------------------------------------------------------------- 窗口 */

function stopPoll() {
  if (POLL) {
    clearInterval(POLL);
    POLL = null;
  }
}

export function openFileshare() {
  const el = box();
  if (!el) return;
  const body = $('#fileshare-body');
  if (body && !body.dataset.ready) {
    body.innerHTML = skeletonHTML();
    body.dataset.ready = '1';
  }
  el.hidden = false;
  el.classList.remove('hidden');
  stopPoll();
  paint();
  refresh();
  POLL = setInterval(refresh, POLL_MS);
  const close = $('#fileshare-close');
  if (close) close.focus();
}

export function closeFileshare() {
  const el = box();
  if (!el) return;
  el.classList.add('hidden');
  el.hidden = true;
  stopPoll();
}

function onClick(e) {
  if (e.target.closest('#fileshare-open')) {
    e.preventDefault();
    return openFileshare();
  }
  if (e.target.closest('#fileshare-close') || e.target === box()) return closeFileshare();
  if (!fileshareOpen()) return;
  const syncOpen = e.target.closest('[data-fs-sync-open]');
  if (syncOpen) {
    return openSyncForm({
      peer_id: syncOpen.dataset.peerId,
      peer_name: syncOpen.dataset.peerName,
      share_id: syncOpen.dataset.shareId,
      share_name: syncOpen.dataset.shareName,
    });
  }
  if (e.target.closest('#fs-sync-cancel')) return closeSyncForm();
  const syncSave = e.target.closest('#fs-sync-save');
  if (syncSave) return saveSync(syncSave);
  if (e.target.closest('#fs-sync-browse')) return browseSync();
  const syncRun = e.target.closest('[data-fs-sync-run]');
  if (syncRun) return runSync(syncRun.dataset.fsSyncRun, syncRun);
  const syncToggle = e.target.closest('[data-fs-sync-toggle]');
  if (syncToggle) {
    return toggleSync(syncToggle.dataset.fsSyncToggle,
      syncToggle.dataset.enable === '1', syncToggle);
  }
  const syncRemove = e.target.closest('[data-fs-sync-remove]');
  if (syncRemove) {
    return removeSync(syncRemove.dataset.fsSyncRemove, syncRemove.dataset.name, syncRemove);
  }
  if (e.target.closest('#fs-add-toggle')) return openForm();
  if (e.target.closest('#fs-cancel')) return closeForm(true);
  const save = e.target.closest('#fs-save');
  if (save) return saveShare(save);
  if (e.target.closest('#fs-browse')) return browse();
  const rm = e.target.closest('[data-fs-remove]');
  if (rm) return removeShare(rm.dataset.fsRemove, rm.dataset.fsName, rm);
  const mt = e.target.closest('[data-fs-mount]');
  if (mt) return mount(mt);
  const um = e.target.closest('[data-fs-unmount]');
  if (um) return unmount(um);
}

export function bindFileshare() {
  if (BOUND) return;
  BOUND = true;
  document.addEventListener('click', onClick);
  document.addEventListener('keydown', (e) => {
    if (!fileshareOpen()) return;
    if (e.key === 'Escape') {
      // 先收内联表单，再关窗口：避免填到一半被 Esc 直接丢掉上下文
      const syncForm = $('#fs-sync-form');
      if (syncForm && !syncForm.hidden) return closeSyncForm();
      const addForm = $('#fs-form');
      if (addForm && !addForm.hidden) return closeForm(true);
      return closeFileshare();
    }
    if (e.key === 'Enter' && e.target && e.target.id === 'fs-letter') {
      e.preventDefault();
      const btn = $('[data-fs-mount]');
      if (btn) mount(btn);
    }
  });
}
