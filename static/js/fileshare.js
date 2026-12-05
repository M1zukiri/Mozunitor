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
const SNAP_ACTION_LABEL = { restore: '恢复', overwrite: '覆盖', skip: '跳过', extra: '保留' };
const SNAPSHOT_HOURS = [[0, '关闭'], [1, '1 小时'], [6, '6 小时'], [24, '24 小时'], [72, '72 小时']];

let STATE = null;       // 最近一次 /api/fileshare/state 的响应
let READ_ERROR = '';    // 最近一次读取失败原因（原样显示，后端错误不改写）
let MOUNT_ERROR = '';   // 最近一次挂载/卸载失败原因
let SYNC_TARGET = null; // 发起同步任务的远端共享 {peer_id,peer_name,share_id,share_name}
let SHARE_EDIT_ID = null; // 非空 = 共享表单处于编辑态
let SNAP = null;        // 快照面板：{id,name,snapshots,loaded,error}
let CONF = { rows: [], roots: [], error: '', loading: false, truncated: false,
             total: 0, query: '', filter: 'all', busy: false, actionError: '',
             detail: null, detailError: '', selected: '' };  // 冲突副本面板
let CONF_TIMER = null;    // 面板打开时的冲突轮询
let PAIR = null;        // 最近一次配对码 {code,url,fingerprint,expires_at}；只留在页面内存
let PAIR_ERROR = '';    // 生成配对码失败原因（后端 error 原文）
let DEVICES = null;     // /api/devices 的设备清单；null = 还没读到
let DEV_ERROR = '';     // 设备清单读取失败原因
let POLL = null;
let TICK = null;        // 同步「下次重试」倒计时（1 秒）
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

/* ---------------------------------------------------------------- 冲突副本 */

function conflictKey(c) { return `${c.root}|${c.path}`; }

function formatStamp(stamp) {
  const m = String(stamp || '').match(/^(\d{4})(\d{2})(\d{2})-(\d{2})(\d{2})(\d{2})$/);
  return m ? `${m[1]}-${m[2]}-${m[3]} ${m[4]}:${m[5]}` : String(stamp || '');
}

function conflictsHTML() {
  if (CONF.error) {
    return `<div class="empty fs-unavailable">冲突读取失败：${esc(CONF.error)}</div>`;
  }
  if (CONF.loading && !CONF.rows.length) return '<div class="empty">正在扫描冲突副本…</div>';
  const q = CONF.query.trim().toLowerCase();
  const rows = CONF.rows.filter((c) => {
    if (CONF.filter === 'text' && c.kind !== 'text') return false;
    if (CONF.filter === 'binary' && c.kind !== 'binary') return false;
    if (CONF.filter === 'missing' && (c.original_info || {}).exists !== false) return false;
    return !q || `${c.path} ${c.root_label}`.toLowerCase().includes(q);
  });
  if (!rows.length) {
    return `<div class="empty">${CONF.rows.length ? '没有匹配的冲突副本' : '没有冲突副本'}</div>`;
  }
  const groups = new Map();
  for (const c of rows) {
    if (!groups.has(c.root_label)) groups.set(c.root_label, []);
    groups.get(c.root_label).push(c);
  }
  return [...groups.entries()].map(([label, list]) => {
    list.sort((a, b) => String(b.stamp || '').localeCompare(String(a.stamp || ''))
      || a.path.localeCompare(b.path));
    return '<div class="fs-conflict-group"><div class="fs-conflict-group-head">'
      + `<span>${esc(label)}</span><span class="count">${list.length}</span></div>`
      + list.map(conflictRowHTML).join('') + '</div>';
  }).join('');
}

function conflictRowHTML(c) {
  const orig = c.original_info || {};
  const missing = orig.exists === false;
  const kind = c.kind === 'binary' ? '二进制' : '文本';
  const sel = CONF.selected === conflictKey(c) ? ' fs-conflict-row--sel' : '';
  const slash = c.path.lastIndexOf('/');
  const name = slash >= 0 ? c.path.slice(slash + 1) : c.path;
  const dir = slash >= 0 ? c.path.slice(0, slash) : '';
  return `<button type="button" class="fs-conflict-row${sel}"
      data-fs-conflict-root="${esc(c.root)}"
      data-fs-conflict-path="${esc(c.path)}">
      <span class="fs-conflict-name">${esc(name)}</span>
      ${dir ? `<span class="fs-conflict-dir">${esc(dir)}</span>` : ''}
      <span class="fs-conflict-tags">
        <span class="badge badge--${c.kind === 'binary' ? 'info' : 'ok'}">${kind}</span>
        ${missing ? '<span class="badge badge--warning">当前文件缺失</span>' : ''}
        <span class="badge">${fmtSize(c.size)}</span>
        <span class="fs-conflict-time">${formatStamp(c.stamp)}</span>
      </span>
    </button>`;
}

function diffHTML(text) {
  if (!text) return '';
  let oldNo = 0;
  let newNo = 0;
  const out = [];
  for (const raw of text.split('\n')) {
    let cls = 'ctx';
    let on = '';
    let nn = '';
    let sign = ' ';
    let body = raw;
    const hunk = raw.match(/^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/);
    if (hunk) {
      oldNo = Number(hunk[1]);
      newNo = Number(hunk[2]);
      cls = 'hunk';
      body = raw;
    } else if (raw.startsWith('+++') || raw.startsWith('---')
               || raw.startsWith('diff ') || raw.startsWith('index ')) {
      cls = 'meta';
    } else if (raw.startsWith('+')) {
      cls = 'add'; sign = '+'; nn = newNo++; body = raw.slice(1);
    } else if (raw.startsWith('-')) {
      cls = 'del'; sign = '-'; on = oldNo++; body = raw.slice(1);
    } else if (raw.startsWith(' ')) {
      on = oldNo++; nn = newNo++; body = raw.slice(1);
    }
    out.push(`<div class="fs-diff-line fs-diff-${cls}">`
      + `<span class="fs-diff-ln">${on}</span><span class="fs-diff-ln">${nn}</span>`
      + `<span class="fs-diff-sign">${sign}</span><code>${esc(body)}</code></div>`);
  }
  return `<div class="fs-diff">${out.join('')}</div>`;
}

function conflictDetailHTML() {
  if (CONF.detailError) return `<p class="fs-err">${esc(CONF.detailError)}</p>`;
  const d = CONF.detail;
  if (!d) return '<div class="empty">点一行查看副本与当前文件的差异</div>';
  const exists = !!d.original_exists;
  const head = `<div class="fs-conflict-dhead"><strong>${esc(d.name)}</strong>
    <span class="hint">冲突副本（${fmtSize(d.size)}） → 当前文件 ${esc(d.original)}
      ${exists ? `（${fmtSize(d.original_size)}）` : '（不存在）'}</span></div>`;
  const actions = `<div class="fs-conflict-actions">
      <button type="button" class="btn btn-sm btn-primary" data-fs-conflict-act="use_copy"
        ${CONF.busy ? 'disabled' : ''}>用副本覆盖当前</button>
      <button type="button" class="btn btn-sm danger" data-fs-conflict-act="keep_current"
        ${CONF.busy || !exists ? 'disabled' : ''}>保留当前，删除副本</button>
      <button type="button" class="btn btn-sm" data-fs-conflict-copy>复制路径</button>
      ${CONF.busy ? '<span class="hint">处理中…</span>' : ''}
    </div>` + (CONF.actionError ? `<p class="fs-err">${esc(CONF.actionError)}</p>` : '');
  if (d.note) return head + actions + `<p class="hint">${esc(d.note)}</p>`;
  return head + actions + diffHTML(d.diff)
    + (d.truncated ? '<p class="hint">差异过长，已截断。</p>' : '');
}

async function conflictAction(op) {
  const d = CONF.detail;
  if (!d || CONF.busy) return;
  const useCopy = op === 'use_copy';
  const ok = await askConfirm({
    title: useCopy ? `用副本覆盖「${d.original}」？` : `删除副本「${d.name}」？`,
    message: useCopy
      ? '当前文件先归档到共享归档目录，再用副本内容覆盖。'
      : '当前文件保留，冲突副本删除；副本先归档。',
    code: useCopy ? 'FILESHARE_CONFLICT_USE_COPY' : 'FILESHARE_CONFLICT_KEEP_CURRENT',
    badge: '冲突',
    detail: useCopy ? '覆盖后不能从面板撤销。' : '需要恢复时到归档目录取回。',
    ok: useCopy ? '覆盖' : '删除副本',
    danger: useCopy,
  });
  if (!ok) return;
  CONF.busy = true;
  CONF.actionError = '';
  renderConflicts();
  try {
    const r = await authFetch('/api/fileshare/conflict', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ op, root: d.root, path: d.path }),
    });
    const body = await r.json().catch(() => ({}));
    if (!r.ok || body.ok === false) throw new Error(body.error || `HTTP ${r.status}`);
    toast(useCopy ? '已用副本覆盖当前文件' : '已删除冲突副本');
    CONF.detail = null;
    CONF.selected = '';
    await loadConflicts(true);
  } catch (e) {
    CONF.actionError = String(e);
  } finally {
    CONF.busy = false;
    renderConflicts();
  }
}

async function copyConflictPath() {
  const d = CONF.detail;
  if (!d) return;
  try {
    await navigator.clipboard.writeText(d.full_path || d.path);
    toast('已复制路径');
  } catch (e) {
    toast('复制失败，请手动选择路径');
  }
}

function renderConflicts() {
  const list = $('#fs-conflict-list');
  if (list) list.innerHTML = conflictsHTML();
  const detail = $('#fs-conflict-detail');
  if (detail) detail.innerHTML = conflictDetailHTML();
  const count = $('#fs-conflict-count');
  if (count) count.textContent = `${CONF.rows.length}${CONF.truncated ? '+' : ''}`;
}

async function loadConflicts(force = false) {
  if (CONF.loading) return;
  CONF.loading = true;
  CONF.error = '';
  renderConflicts();
  try {
    const r = await authFetch('/api/fileshare/conflicts', { cache: 'no-store' });
    const d = await r.json().catch(() => ({}));
    if (!r.ok || d.ok === false) throw new Error(d.error || `HTTP ${r.status}`);
    CONF.rows = Array.isArray(d.conflicts) ? d.conflicts : [];
    CONF.roots = Array.isArray(d.roots) ? d.roots : [];
    CONF.truncated = !!d.truncated;
    CONF.total = Number(d.total) || CONF.rows.length;
    if (!force && CONF.rows.length && !CONF.selected) {
      CONF.selected = '';
    }
    if (CONF.selected && !CONF.rows.some((c) => conflictKey(c) === CONF.selected)) {
      CONF.selected = '';
      CONF.detail = null;
    }
  } catch (e) {
    CONF.error = String(e);
    CONF.rows = [];
  } finally {
    CONF.loading = false;
    renderConflicts();
  }
}

function stopConflictPoll() {
  if (CONF_TIMER) {
    clearInterval(CONF_TIMER);
    CONF_TIMER = null;
  }
}

function startConflictPoll() {
  stopConflictPoll();
  CONF_TIMER = setInterval(() => {
    const section = $('#fs-conflicts');
    if (section && !section.hidden && !CONF.loading) loadConflicts(true);
  }, 10000);
}

async function openConflicts() {
  const section = $('#fs-conflicts');
  if (!section) return;
  section.hidden = false;
  CONF.detail = null;
  CONF.detailError = '';
  CONF.actionError = '';
  renderConflicts();
  startConflictPoll();
  await loadConflicts(true);
}

function closeConflicts() {
  const section = $('#fs-conflicts');
  if (section) section.hidden = true;
  stopConflictPoll();
  CONF.selected = '';
  CONF.detail = null;
  CONF.detailError = '';
  CONF.actionError = '';
  renderConflicts();
}

async function showConflictDetail(root, path) {
  CONF.selected = `${root}|${path}`;
  CONF.detail = null;
  CONF.detailError = '';
  CONF.actionError = '';
  renderConflicts();
  try {
    const q = `root=${encodeURIComponent(root)}&path=${encodeURIComponent(path)}`;
    const r = await authFetch(`/api/fileshare/conflict?${q}`, { cache: 'no-store' });
    const d = await r.json().catch(() => ({}));
    if (!r.ok || d.ok === false) throw new Error(d.error || `HTTP ${r.status}`);
    CONF.detail = d.conflict || null;
  } catch (e) {
    CONF.detailError = String(e);
  }
  renderConflicts();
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

/* 归档/快照设置 → 卡片徽标；老后端没有这三个字段时不显示徽标（降级不报错）。 */
function shareBadge(s) {
  const hasAny = s.archive_days != null || s.snapshot_hours != null || s.snapshot_keep != null;
  if (!hasAny) return '';
  const days = s.archive_days != null ? Number(s.archive_days) : 30;
  const hours = s.snapshot_hours != null ? Number(s.snapshot_hours) : 24;
  const keep = s.snapshot_keep != null ? Number(s.snapshot_keep) : 7;
  const archive = days > 0 ? `归档 ${days} 天` : '无归档';
  const snap = hours > 0 ? `快照 ${hours}h×${keep}` : '无快照';
  return `<span class="badge badge--info fs-share-badge">${esc(archive)} · ${esc(snap)}</span>`;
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
    + shareBadge(s)
    + `</div>
        <div class="fs-path" title="${esc(s.path)}">${esc(s.path)}</div>`
    + (s.error ? `<div class="fs-share-err">${esc(s.error)}</div>` : '')
    + `</div>
      <div class="fs-share-actions">
        <button type="button" class="btn btn-sm" data-fs-snap-open="${esc(s.id)}"
          data-name="${esc(s.name)}">快照</button>
        <button type="button" class="btn btn-sm" data-fs-edit="${esc(s.id)}"${roAttr()}>编辑</button>
        <button type="button" class="btn btn-sm danger" data-fs-remove="${esc(s.id)}"
          data-fs-name="${esc(s.name)}"${roAttr()}>删除</button>
      </div>
    </div>`).join('');
}

/* 对端不可浏览的原因：后端 reason 区分「旧节点没有该服务」与「新节点没声明共享」，
   老后端不下发 reason 时只给中性说明，不猜版本。 */
function peerWhy(p) {
  const reason = String((p && p.reason) || '');
  if (reason === 'old-node') return '该设备运行 1.2 或更早版本，只放行服务隧道，不支持文件共享。';
  if (reason === 'no-share') return '该设备还没有开放共享目录：在对端「文件共享」页添加共享后，这里就能浏览。';
  return '该设备不支持文件共享。';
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
      ? `<div class="empty">${peerWhy(p)}</div>`
      : `<details class="fs-remote-shares"${online ? ' open' : ''}>`
        + `<summary>共享目录 ${shares.length}</summary>${list}</details>`;
    return `<div class="fs-device${online ? '' : ' off'}" data-fs-peer="${esc(p.id)}">
        <div class="fs-device-head">
          <span class="fs-dot" data-state="${online ? 'on' : 'off'}" title="${esc(meta)}"></span>
          <strong class="fs-device-name">${esc(p.name || p.id)}</strong>`
      + (support ? `<span class="badge">${p.reason === 'no-share' ? '无共享' : '不支持'}</span>` : '')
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

/* 同步任务状态：后端新字段 state 优先；老后端没有时按 error/enabled/progress 推断。 */
function syncStateKey(t) {
  const explicit = String((t && t.state) || '').toLowerCase();
  if (explicit) return explicit;
  if (t.error) return 'error';
  if (t.enabled === false) return 'paused';
  const pr = (t && t.progress) || {};
  if (pr.running) return pr.phase ? 'transferring' : 'scanning';
  return 'idle';
}

function fmtCountdown(sec) {
  const s = Math.max(0, Math.round(Number(sec) || 0));
  const m = Math.floor(s / 60);
  return `${String(m).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
}

/* resume 的形态由后端定：兼容数字、[已传, 总量]、{done,total} 三种；0/空表示无。 */
function resumeText(resume) {
  if (resume == null || resume === 0 || resume === '' || resume === false) return '';
  if (Array.isArray(resume)) {
    if (!resume.length) return '';
    return `当前文件 ${fmtSize(resume[0])} / ${fmtSize(resume[1])}`;
  }
  if (typeof resume === 'object') {
    const done = resume.done ?? resume.transferred ?? resume.current ?? resume[0];
    const total = resume.total ?? resume.size ?? resume[1];
    if (done == null && total == null) return '';
    return `当前文件 ${fmtSize(done)} / ${fmtSize(total)}`;
  }
  const n = Number(resume);
  return Number.isFinite(n) && n > 0 ? `当前文件已传 ${fmtSize(n)}` : '';
}

function nextTryText(epoch) {
  const left = Number(epoch) - Date.now() / 1000;
  return left <= 0 ? '即将重试' : fmtCountdown(left);
}

function syncStateHTML(t, stateKey) {
  const err = String(t.error || '');
  const reason = String(t.waiting_reason || '');
  const nextTry = Number(t.next_try || 0);
  if (stateKey === 'waiting') {
    const cd = nextTry
      ? `，下次重试 <span class="fs-countdown" data-fs-next-try="${esc(nextTry)}">`
        + `${esc(nextTryText(nextTry))}</span>`
      : '';
    return `<div class="fs-task-state wait">等待对端（${esc(reason || '原因未知')}${cd}）</div>`;
  }
  if (stateKey === 'retrying') {
    const tries = (t && (t.retries ?? t.retry_count ?? t.attempts ?? t.attempt ?? t.tries))
      ?? (t && t.progress ? t.progress.attempts : undefined);
    const n = tries != null && Number(tries) > 0 ? `（第 ${esc(tries)} 次）` : '';
    return `<div class="fs-task-state retry">重试中${n}${reason ? ' · ' + esc(reason) : ''}</div>`;
  }
  if (stateKey === 'transferring') {
    const extra = resumeText(t.resume);
    return `<div class="fs-task-state run">传输中${extra ? ' · ' + esc(extra) : ''}</div>`;
  }
  if (stateKey === 'scanning') return '<div class="fs-task-state run">扫描中</div>';
  if (stateKey === 'error') {
    return `<div class="fs-task-state bad">错误：${esc(err || reason || '未知错误')}</div>`;
  }
  if (stateKey === 'paused') return '<div class="fs-task-state">已暂停</div>';
  return `<div class="fs-task-state">空闲${t.last_ok ? ' · 最近成功 ' +
    esc(ago(t.last_ok)) : ''}</div>`;
}

function syncProgressHTML(t, stateKey) {
  const pr = (t && t.progress) || {};
  const done = Number(pr.done || 0);
  const total = Number(pr.total || 0);
  const bits = [`${done}/${total} 文件`];
  if (pr.bytes) bits.push(fmtSize(pr.bytes));
  if (pr.speed_bps) bits.push(`${fmtSize(pr.speed_bps)}/s`);
  const text = bits.join(' · ');
  const active = pr.running || stateKey === 'scanning'
    || stateKey === 'transferring' || stateKey === 'retrying';
  if (!active) return `<div class="fs-task-progress-text">${esc(text)}</div>`;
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
  if (st.conflicts) bits.push(`累计冲突 ${esc(st.conflicts)}`);
  if (st.deletes) bits.push(`删除 ${esc(st.deletes)}`);
  return bits.length ? `<div class="fs-task-stats">${bits.join(' · ')}</div>` : '';
}

function syncTaskHTML(t) {
  const id = String(t.id || '');
  const stateKey = syncStateKey(t);
  const paused = stateKey === 'paused' || t.enabled === false;
  const mode = SYNC_MODE_LABEL[t.mode] || t.mode || '双向';
  const target = [t.peer_name || t.peer_id || '', t.share_name || '']
    .filter(Boolean).join(' · ');
  const actions = '<div class="fs-task-actions">'
    + (t.enabled === false ? ''
       : `<button type="button" class="btn btn-sm" data-fs-sync-run="${esc(id)}"${roAttr()}>立即同步</button>`)
    + `<button type="button" class="btn btn-sm" data-fs-sync-toggle="${esc(id)}"`
    + ` data-enable="${t.enabled === false ? '1' : '0'}"${roAttr()}>${t.enabled === false ? '继续' : '暂停'}</button>`
    + `<button type="button" class="btn btn-sm" data-fs-sync-ignore="${esc(id)}"${roAttr()}>排除</button>`
    + `<button type="button" class="btn btn-sm danger" data-fs-sync-remove="${esc(id)}"`
    + ` data-name="${esc(t.name || id)}"${roAttr()}>删除</button>`
    + '</div>';
  const cls = 'fs-task'
    + (stateKey === 'error' ? ' bad' : '')
    + (paused ? ' paused' : '');
  return `<div class="${cls}" data-fs-task="${esc(id)}" data-state="${esc(stateKey)}">
      <div class="fs-task-main">
        <div class="fs-task-title"><strong>${esc(t.name || id)}</strong>`
    + `<span class="badge badge--${t.mode === 'pull' ? 'warning' : 'info'}">${esc(mode)}</span>`
    + (paused ? '<span class="badge">已暂停</span>' : '')
    + `</div>
        <div class="fs-path" title="${esc(t.local_path || '')}">${esc(t.local_path || '')}</div>`
    + `<div class="fs-task-meta" title="${esc(target)}">${esc(target || '对端 · 共享未知')}</div>`
    + syncStateHTML(t, stateKey) + syncProgressHTML(t, stateKey) + syncStatsHTML(t)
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
      <label class="fs-field"><span class="fs-field-label">排除规则（可选）</span>
        <textarea id="fs-sync-ignore" rows="3" spellcheck="false"
          placeholder="每行一条，如 论文/temp/**&#10;*.tmp"></textarea></label>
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
  const ignoreText = String(($('#fs-sync-ignore') || {}).value || '');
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
      remote_path: '', ignore: ignoreText.split(/\r?\n/),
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

function openIgnoreForm(t) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const form = $('#fs-sync-form');
  if (!form) return;
  const id = String(t.id || '');
  const patterns = Array.isArray(t.ignore) ? t.ignore : [];
  form.innerHTML = `<div class="fs-sync-form-box">
      <div class="fs-sync-target">排除规则：<strong>${esc(t.name || id)}</strong></div>
      <label class="fs-field"><span class="fs-field-label">每行一条，支持通配符</span>
        <textarea id="fs-sync-ignore" rows="5" spellcheck="false"
          placeholder="论文/temp/**">${esc(patterns.join('\n'))}</textarea></label>
      <p class="fs-msg" id="fs-sync-msg" role="status"></p>
      <div class="fs-form-actions">
        <button type="button" class="btn btn-sm" id="fs-sync-cancel">取消</button>
        <button type="button" class="btn btn-sm btn-primary" id="fs-sync-ignore-save"
          data-id="${esc(id)}"${roAttr()}>保存</button>
      </div>
    </div>`;
  form.hidden = false;
}

async function saveIgnore(btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const id = btn && btn.dataset ? String(btn.dataset.id || '') : '';
  const raw = String(($('#fs-sync-ignore') || {}).value || '');
  if (btn) btn.disabled = true;
  setSyncMsg('');
  try {
    const d = await postJSON('/api/fileshare/sync', {
      op: 'update', id, ignore: raw.split(/\r?\n/),
    });
    if (Array.isArray(d.tasks)) STATE = Object.assign({}, STATE, { sync: { tasks: d.tasks } });
    toast('排除规则已保存', 'ok');
    closeSyncForm();
    await refresh();
  } catch (e) {
    setSyncMsg(`保存失败：${e}`, 'bad');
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

/* 共享表单（添加/编辑共用）：名称、路径、权限 + 归档保留天数 / 快照频率 / 快照保留份数。 */
/* ---------------------------------------------------------------- 快照 */

function fmtSnapTime(ts, at) {
  const m = String(ts || '').match(/^(\d{4})(\d{2})(\d{2})-(\d{2})(\d{2})(\d{2})$/);
  if (m) return `${m[1]}-${m[2]}-${m[3]} ${m[4]}:${m[5]}:${m[6]}`;
  const sec = Number(at || 0);
  if (sec > 0) {
    const d = new Date(sec * 1000);
    if (!Number.isNaN(d.getTime())) {
      return d.toLocaleString('zh-CN', { hour12: false });
    }
  }
  return String(ts || '—');
}

function snapShare() {
  if (!SNAP || !STATE) return null;
  return (STATE.shares || []).find((s) => String(s.id) === String(SNAP.id)) || null;
}

function snapHintHTML() {
  const share = snapShare();
  if (!share || share.snapshot_hours == null) return '';
  const hours = Number(share.snapshot_hours);
  const keep = Number(share.snapshot_keep != null ? share.snapshot_keep : 7);
  return hours > 0
    ? `每 ${hours} 小时自动快照，保留 ${keep} 份。`
    : '自动快照已关闭；下面可手动创建。';
}

function renderSnapPanel() {
  const panel = $('#fs-snap');
  if (!panel || !SNAP) return;
  panel.hidden = false;
  const title = $('#fs-snap-title');
  if (title) title.textContent = `快照 · ${SNAP.name || SNAP.id}`;
  const hint = $('#fs-snap-hint');
  if (hint) hint.textContent = snapHintHTML();
  const count = $('#fs-snap-count');
  if (count) count.textContent = String((SNAP.snapshots || []).length);
  const create = $('#fs-snap-create');
  if (create) {
    const ro = isReadOnly();
    create.disabled = ro;
    create.title = ro ? RO_HINT : '';
  }
  const list = $('#fs-snap-list');
  if (!list) return;
  if (SNAP.error) {
    list.innerHTML = `<div class="empty fs-unavailable">快照读取失败：${esc(SNAP.error)}</div>`;
    return;
  }
  if (!SNAP.loaded) {
    list.innerHTML = '<div class="empty">载入中…</div>';
    return;
  }
  const rows = SNAP.snapshots || [];
  if (!rows.length) {
    list.innerHTML = '<div class="empty">还没有快照：点「立即快照」创建一份。</div>';
    return;
  }
  list.innerHTML = rows.map((s) => {
    const ts = String(s.ts || '');
    return `<div class="fs-snap-row" data-ts="${esc(ts)}">
        <div class="fs-snap-main">
          <strong class="fs-snap-time">${esc(fmtSnapTime(ts, s.at))}</strong>
          <span class="fs-snap-meta">${esc(s.files != null ? s.files : 0)} 个文件 · `
      + `${esc(fmtSize(s.bytes))}</span>
        </div>
        <button type="button" class="btn btn-sm" data-fs-snap-restore="${esc(ts)}"${roAttr()}>恢复</button>
      </div>`;
  }).join('');
}

function setSnapMsg(text, tone) {
  const el = $('#fs-snap-msg');
  if (!el) return;
  el.textContent = text || '';
  el.dataset.tone = tone || '';
}

function openSnapshots(id) {
  const share = (STATE && (STATE.shares || []).find((s) => String(s.id) === String(id)));
  if (!share) return toast('共享目录不存在，可能已被删除', 'bad');
  SNAP = { id: String(share.id), name: share.name, snapshots: [], loaded: false, error: '' };
  setSnapMsg('');
  renderSnapPanel();
  loadSnapshots();
}

function closeSnapshots() {
  SNAP = null;
  const panel = $('#fs-snap');
  if (panel) panel.hidden = true;
}

async function loadSnapshots() {
  const cur = SNAP;
  if (!cur) return;
  try {
    const r = await authFetch(
      `/api/fileshare/snapshot?share=${encodeURIComponent(cur.id)}`, { cache: 'no-store' });
    const d = await r.json().catch(() => ({}));
    if (!SNAP || SNAP.id !== cur.id) return;
    if (!r.ok || d.ok === false) throw new Error(d.error || `HTTP ${r.status}`);
    SNAP.snapshots = Array.isArray(d.snapshots) ? d.snapshots : [];
    SNAP.error = '';
  } catch (e) {
    if (!SNAP || SNAP.id !== cur.id) return;
    SNAP.error = String(e);
  }
  SNAP.loaded = true;
  renderSnapPanel();
}

async function createSnapshot(btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  if (!SNAP) return;
  if (btn) btn.disabled = true;
  setSnapMsg('');
  try {
    await postJSON('/api/fileshare/snapshot', { op: 'create', share: SNAP.id });
    toast('快照已创建', 'ok');
    setSnapMsg('快照已创建。', 'ok');
    await loadSnapshots();
    await refresh();
  } catch (e) {
    setSnapMsg(`创建快照失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

/* 恢复确认层：完整列出 plan 名单（恢复/覆盖/跳过逐行 + extra 单独提示）。 */
function restoreConfirmHTML(plan) {
  const files = Array.isArray(plan && plan.files) ? plan.files : [];
  const extra = Array.isArray(plan && plan.extra) ? plan.extra : [];
  const counts = (plan && plan.counts) || {};
  const groupCount = (action) => (counts[action] != null
    ? counts[action] : files.filter((f) => f.action === action).length);
  const snap = plan && plan.snapshot;
  // 后端 plan.snapshot 是时间戳字符串；也兼容 {ts, at} 对象
  const snapTs = typeof snap === 'string' ? snap : (snap && snap.ts);
  const snapAt = snap && typeof snap === 'object' ? snap.at : 0;
  const restorable = files.filter((f) => f.action === 'restore' || f.action === 'overwrite');
  const rows = files.map((f) => `<div class="fs-restore-row" data-action="${esc(f.action)}">
      <span class="fs-restore-action" data-action="${esc(f.action)}">`
    + `${esc(SNAP_ACTION_LABEL[f.action] || f.action || '—')}</span>
      <span class="fs-restore-path" title="${esc(f.path)}">${esc(f.path)}</span>
      <span class="fs-restore-size">${esc(fmtSize(f.size))}</span>
    </div>`).join('');
  const extraRows = extra.map((x) => `<div class="fs-restore-row" data-action="extra">
      <span class="fs-restore-action" data-action="extra">保留</span>
      <span class="fs-restore-path" title="${esc(x.path)}">${esc(x.path)}</span>
      <span class="fs-restore-size">${esc(fmtSize(x.size))}</span>
    </div>`).join('');
  return `<div class="fs-confirm-box" role="dialog" aria-modal="true">
      <div class="fs-confirm-head">
        <h3>恢复快照 ${esc(fmtSnapTime(snapTs, snapAt))}</h3>
        <p class="fs-confirm-note">按下面的名单恢复到共享「${esc(SNAP ? SNAP.name : '')}」：
          恢复 ${groupCount('restore')} · 覆盖 ${groupCount('overwrite')} · 跳过 ${groupCount('skip')}。</p>
      </div>
      <div class="fs-restore-list">${rows || '<div class="empty">没有需要恢复的文件</div>'}</div>
      ${extra.length
    ? `<div class="fs-restore-extra">
           <p class="warnrow bad">快照之后新增的文件，不会被删除（${extra.length} 个）：</p>
           ${extraRows}</div>`
    : '<p class="noterow">快照之后新增的文件，不会被删除。</p>'}
      <p class="fs-msg" id="fs-restore-msg" role="status"></p>
      <div class="fs-confirm-actions">
        <button type="button" class="btn btn-sm" id="fs-restore-cancel">取消</button>
        <button type="button" class="btn btn-sm btn-primary" id="fs-restore-ok"
          ${restorable.length ? '' : 'disabled'}>确认恢复（${restorable.length} 个）</button>
      </div>
    </div>`;
}

function confirmRestore(plan) {
  return new Promise((resolve) => {
    const host = box();
    if (!host) return resolve(false);
    const old = $('#fs-restore-confirm');
    if (old) old.remove();
    const wrap = document.createElement('div');
    wrap.className = 'fs-confirm';
    wrap.id = 'fs-restore-confirm';
    wrap.innerHTML = restoreConfirmHTML(plan);
    host.appendChild(wrap);
    const onKey = (e) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        settle(false);
      }
    };
    const settle = (value) => {
      wrap.remove();
      document.removeEventListener('keydown', onKey, true);
      resolve(value);
    };
    wrap.addEventListener('click', (e) => {
      if (e.target === wrap) return settle(false);
      if (e.target.closest('#fs-restore-cancel')) return settle(false);
      const ok = e.target.closest('#fs-restore-ok');
      if (ok) {
        if (ok.disabled) return;
        ok.disabled = true;
        return settle(true);
      }
    });
    document.addEventListener('keydown', onKey, true);
    const okBtn = $('#fs-restore-ok');
    if (okBtn && !okBtn.disabled) okBtn.focus();
  });
}

async function restoreSnapshot(ts, btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  if (!SNAP) return;
  const snapId = SNAP.id;
  if (btn) btn.disabled = true;
  try {
    const planned = await postJSON('/api/fileshare/snapshot',
      { op: 'plan', share: snapId, ts });
    const plan = planned.plan || {};
    const files = Array.isArray(plan.files) ? plan.files : [];
    const paths = files.filter((f) => f.action === 'restore' || f.action === 'overwrite')
      .map((f) => String(f.path || '')).filter(Boolean);
    if (!paths.length) {
      setSnapMsg('快照与当前目录一致，没有需要恢复的文件。', 'warn');
      toast('没有需要恢复的文件', 'warn');
      return;
    }
    const ok = await confirmRestore(plan);
    if (!ok) return;
    const done = await postJSON('/api/fileshare/snapshot',
      { op: 'restore', share: snapId, ts, paths });
    const result = done.result || {};
    const errors = Array.isArray(result.errors) ? result.errors : [];
    const text = `恢复完成：恢复 ${Number(result.restored || 0)} 个，覆盖 `
      + `${Number(result.overwritten || 0)} 个，归档 ${Number(result.archived || 0)} 个`
      + (errors.length ? `，${errors.length} 个失败` : '');
    setSnapMsg(text + (errors.length ? `：${errors.slice(0, 3).map((e) => e.path).join('、')}` : ''),
      errors.length ? 'bad' : 'ok');
    toast(errors.length ? `恢复部分失败：${errors.length} 个文件` : '恢复完成', errors.length ? 'bad' : 'ok');
    await refresh();
    await loadSnapshots();
  } catch (e) {
    setSnapMsg(`恢复失败：${e}`, 'bad');
    toast(`恢复失败：${e}`, 'bad');
  } finally {
    if (btn) btn.disabled = false;
  }
}

function formHTML(s) {
  s = s || {};
  const access = s.access === 'write' ? 'write' : 'read';
  const days = s.archive_days != null ? Number(s.archive_days) : 30;
  const hours = s.snapshot_hours != null ? Number(s.snapshot_hours) : 24;
  const keep = s.snapshot_keep != null ? Number(s.snapshot_keep) : 7;
  const hourOpts = SNAPSHOT_HOURS.map(([value, label]) =>
    `<option value="${value}"${Number(hours) === value ? ' selected' : ''}>`
    + `${esc(label)}</option>`).join('');
  return `<div class="fs-form-fields">
      <div class="fs-form-title" id="fs-form-title">${s.id ? '编辑共享目录' : '添加共享目录'}</div>
      <label class="fs-field"><span class="fs-field-label">名称</span>
        <input id="fs-name" type="text" spellcheck="false" placeholder="例如 文档"
          value="${esc(s.name || '')}"></label>
      <label class="fs-field"><span class="fs-field-label">路径</span>
        <div class="fs-path-row"><input id="fs-path" type="text" spellcheck="false"
          placeholder="D:\\Docs" value="${esc(s.path || '')}"><button type="button"
          class="btn btn-sm" id="fs-browse">浏览…</button></div>
      </label>
      <label class="fs-field"><span class="fs-field-label">权限</span>
        <select id="fs-access">
          <option value="read"${access === 'read' ? ' selected' : ''}>只读</option>
          <option value="write"${access === 'write' ? ' selected' : ''}>读写</option>
        </select></label>
      <div class="fs-field-grid">
        <label class="fs-field"><span class="fs-field-label">归档保留天数（0=关闭）</span>
          <input id="fs-archive-days" type="number" min="0" max="3650" value="${esc(days)}"></label>
        <label class="fs-field"><span class="fs-field-label">快照保留份数</span>
          <input id="fs-snapshot-keep" type="number" min="1" max="100" value="${esc(keep)}"></label>
      </div>
      <label class="fs-field"><span class="fs-field-label">快照频率</span>
        <select id="fs-snapshot-hours">${hourOpts}</select></label>
      <p class="fs-msg" id="fs-form-msg" role="status"></p>
      <div class="fs-form-actions">
        <button type="button" class="btn btn-sm" id="fs-cancel">取消</button>
        <button type="button" class="btn btn-sm btn-primary" id="fs-save"${roAttr()}>保存</button>
      </div>
    </div>`;
}

function skeletonHTML() {
  const roNote = isReadOnly()
    ? `<p class="warnrow bad fs-ro" id="fs-ro">只读会话：挂载 / 卸载 / 添加 / 编辑 / 删除 / 快照创建与恢复 / 同步已禁用；用用户名 + 口令重新登录可恢复。</p>`
    : '<p class="warnrow bad fs-ro hidden" id="fs-ro"></p>';
  return roNote
    + '<div id="fs-status"></div>'
    + '<div class="fs-conflict-bar">'
    + '<button type="button" class="btn btn-sm" id="fs-conflicts-open">冲突副本</button>'
    + '<span class="hint">列出共享与同步目录里的 *.conflict-* 副本；可查看差异，并选择保留当前或用副本覆盖。</span>'
    + '</div>'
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
    + '<section class="fs-conflicts" id="fs-conflicts" hidden>'
    + '<div class="fs-col-head"><h3>冲突副本</h3><span class="count" id="fs-conflict-count"></span>'
    + '<button type="button" class="btn btn-sm" id="fs-conflicts-refresh">刷新</button>'
    + '<button type="button" class="btn btn-sm" id="fs-conflicts-close">关闭</button></div>'
    + '<div class="fs-conflict-toolbar">'
    + '<input type="search" id="fs-conflict-search" placeholder="搜索路径或目录" autocomplete="off" spellcheck="false">'
    + '<select id="fs-conflict-filter">'
    + '<option value="all">全部</option><option value="text">文本</option>'
    + '<option value="binary">二进制</option><option value="missing">当前文件缺失</option></select>'
    + '<span class="hint">每 10 秒自动刷新</span></div>'
    + '<div class="fs-conflict-body">'
    + '<div class="fs-conflict-list" id="fs-conflict-list"></div>'
    + '<div class="fs-conflict-detail" id="fs-conflict-detail"></div>'
    + '</div>'
    + '<p class="fs-msg" id="fs-conflict-msg" role="status"></p>'
    + '</section>'
    + '<section class="fs-snap" id="fs-snap" hidden>'
    + '<div class="fs-snap-head"><h3 id="fs-snap-title">快照</h3>'
    + '<span class="count" id="fs-snap-count"></span>'
    + '<button type="button" class="btn btn-sm" id="fs-snap-close">关闭</button></div>'
    + '<div class="fs-snap-toolbar">'
    + `<button type="button" class="btn btn-sm" id="fs-snap-create"${roAttr()}>立即快照</button>`
    + '<span class="hint" id="fs-snap-hint"></span></div>'
    + '<div class="fs-snap-list" id="fs-snap-list"></div>'
    + '<p class="fs-msg" id="fs-snap-msg" role="status"></p>'
    + '</section>'
    + '<section class="fs-sync" id="fs-sync">'
    + '<div class="fs-col-head"><h3>同步任务</h3><span class="count" id="fs-sync-count"></span></div>'
    + '<div class="fs-sync-list" id="fs-sync-list"></div>'
    + '<div id="fs-sync-form" hidden></div>'
    + '</section>'
    + '<section class="fs-pair" id="fs-pair">'
    + '<div class="fs-col-head"><h3>配对设备</h3>'
    + `<button type="button" class="btn btn-sm" id="fs-pair-start"${roAttr()}${isReadOnly() ? ' hidden' : ''}>生成配对码</button></div>`
    + (isReadOnly()
      ? '<p class="hint fs-pair-hint">只读会话：生成配对码与吊销设备需要管理员权限。</p>'
      : '<p class="hint fs-pair-hint">配对码只用一次，过期后重新生成；手机连上同一网络入口后输入。</p>')
    + '<div class="fs-pair-code-row" id="fs-pair-code-row" hidden>'
    + '<span class="fs-pair-code" id="fs-pair-code"></span>'
    + '<span class="fs-pair-left" id="fs-pair-left"></span></div>'
    + '<div class="fs-pair-meta" id="fs-pair-meta" hidden>'
    + '<span>面板地址 <code id="fs-pair-url"></code></span>'
    + '<span>证书指纹 <code id="fs-pair-fp"></code></span></div>'
    + '<p class="fs-msg" id="fs-pair-msg" role="status"></p>'
    + '<div class="fs-col-head"><h3>已配对设备</h3><span class="count" id="fs-dev-count"></span></div>'
    + '<div class="fs-list" id="fs-devices"></div>'
    + '<p class="fs-msg" id="fs-dev-msg" role="status"></p>'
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

/* ---------------------------------------------------------------- 配对设备 */

/* 与 mozunitor/tls.py 的 format_fingerprint 同形：大写十六进制，每两字符一个冒号。 */
function fpPretty(fp) {
  const hex = String(fp || '').replace(/[^0-9a-f]/gi, '').toUpperCase();
  return hex ? hex.match(/.{1,2}/g).join(':') : '';
}

/* epoch 秒 → 本地时间；设备记录只有 created，轮换时间按可选字段显示。 */
function pairTime(ts) {
  const n = Number(ts);
  if (!Number.isFinite(n) || n <= 0) return '';
  const d = new Date(n * 1000);
  return Number.isNaN(d.getTime()) ? '' : d.toLocaleString('zh-CN', { hour12: false });
}

/* 剩余秒数：expires_at 是后端给的 epoch 秒。 */
function pairLeft() {
  if (!PAIR || !PAIR.expires_at) return 0;
  return PAIR.expires_at - Date.now() / 1000;
}

function devicesHTML() {
  if (isReadOnly()) return '<div class="empty">只读会话：设备清单需要管理员权限</div>';
  if (DEVICES === null) return DEV_ERROR ? '' : '<div class="empty">载入中…</div>';
  const live = DEVICES.filter((d) => d && !d.revoked);
  if (!live.length) return '<div class="empty">还没有配对设备：在手机上用配对码连接</div>';
  return live.map((d) => {
    const id = String(d.id || '');
    const created = pairTime(d.created);
    const rotated = pairTime(d.rotated);
    const when = [created && `创建 ${created}`, rotated && `轮换 ${rotated}`]
      .filter(Boolean).join(' · ');
    return '<div class="fs-device">'
      + '<div class="fs-device-head">'
      + `<span class="fs-device-name" title="${esc(d.name || '')}">${esc(d.name || '设备')}</span>`
      + `<span class="fs-device-meta" title="${esc(id)}">${esc(id.slice(0, 8))}${when ? ` · ${esc(when)}` : ''}</span>`
      + `<button type="button" class="btn btn-sm" data-fs-revoke="${esc(id)}"`
      + ` data-name="${esc(d.name || id)}"${roAttr()}>吊销</button>`
      + '</div></div>';
  }).join('');
}

function paintDevices() {
  const list = $('#fs-devices');
  if (list) list.innerHTML = devicesHTML();
  const count = $('#fs-dev-count');
  if (count) {
    const live = (DEVICES || []).filter((d) => d && !d.revoked);
    count.textContent = DEVICES === null ? '' : String(live.length);
  }
  const msg = $('#fs-dev-msg');
  if (msg) {
    msg.textContent = DEV_ERROR ? `读取失败：${DEV_ERROR}` : '';
    msg.dataset.tone = DEV_ERROR ? 'bad' : '';
  }
}

function paintPair() {
  const row = $('#fs-pair-code-row');
  const meta = $('#fs-pair-meta');
  const has = !!(PAIR && PAIR.code);
  if (row) row.hidden = !has;
  if (meta) meta.hidden = !has;
  if (has) {
    const code = $('#fs-pair-code');
    if (code) code.textContent = PAIR.code;
    const url = $('#fs-pair-url');
    if (url) url.textContent = PAIR.url || '—';
    const fp = $('#fs-pair-fp');
    if (fp) fp.textContent = fpPretty(PAIR.fingerprint) || '—';
  }
  tickPairLeft();
  const msg = $('#fs-pair-msg');
  if (msg) {
    msg.textContent = PAIR_ERROR;
    msg.dataset.tone = PAIR_ERROR ? 'bad' : '';
  }
}

/* 倒计时只改文本，不重绘整段，避免 5 秒轮询打断用户选中配对码。 */
function tickPairLeft() {
  const el = $('#fs-pair-left');
  if (!el) return;
  if (!PAIR || !PAIR.code) {
    el.textContent = '';
    el.dataset.expired = '0';
    return;
  }
  const left = pairLeft();
  el.textContent = left > 0 ? `剩余 ${fmtCountdown(Math.ceil(left))}` : '已过期';
  el.dataset.expired = left > 0 ? '0' : '1';
}

async function loadDevices() {
  if (!fileshareOpen()) return;
  if (isReadOnly()) {
    DEVICES = null;
    DEV_ERROR = '';
    paintDevices();
    return;
  }
  try {
    const r = await authFetch('/api/devices', { cache: 'no-store' });
    const d = await r.json().catch(() => ({}));
    if (!r.ok || d.ok === false) throw new Error(d.error || `HTTP ${r.status}`);
    DEVICES = Array.isArray(d.devices) ? d.devices : [];
    DEV_ERROR = '';
  } catch (e) {
    DEV_ERROR = String((e && e.message) || e);
  }
  paintDevices();
}

async function startPair(btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  PAIR_ERROR = '';
  if (btn) btn.disabled = true;
  paintPair();
  try {
    const d = await postJSON('/api/pair/start', {});
    const pair = d.pair || {};
    const at = Number(pair.expires_at) || 0;
    PAIR = {
      code: String(d.code || pair.code || ''),
      url: String(pair.url || ''),
      fingerprint: String(pair.fingerprint || ''),
      expires_at: at > 0 ? at : Date.now() / 1000 + (Number(d.expires_in) || 0),
    };
  } catch (e) {
    PAIR_ERROR = String((e && e.message) || e);
  } finally {
    if (btn) btn.disabled = isReadOnly();
  }
  paintPair();
}

async function revokeDevice(id, name, btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const ok = await askConfirm({
    title: `吊销设备「${name}」？`,
    message: '吊销后这台设备立即失去令牌，需要重新配对才能再次连接。',
    code: 'DEVICE_REVOKE',
    badge: '设备',
    detail: id,
    ok: '吊销',
    danger: true,
  });
  if (!ok) return;
  if (btn) btn.disabled = true;
  try {
    const d = await postJSON('/api/devices/revoke', { id });
    if (Array.isArray(d.devices)) DEVICES = d.devices;
    DEV_ERROR = '';
    toast('设备已吊销', 'ok');
    paintDevices();
  } catch (e) {
    DEV_ERROR = String((e && e.message) || e);
    paintDevices();
    if (btn) btn.disabled = false;
  }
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

function findShare(id) {
  return (STATE && (STATE.shares || []).find((s) => String(s.id) === String(id))) || null;
}

/* 打开共享表单：不传 id = 添加（默认 30 天 / 24 小时 / 7 份），传 id = 编辑并回填。 */
function openForm(id) {
  const form = $('#fs-form');
  if (!form) return;
  SHARE_EDIT_ID = id || null;
  const share = SHARE_EDIT_ID ? findShare(SHARE_EDIT_ID) : null;
  if (SHARE_EDIT_ID && !share) return toast('共享目录不存在，可能已被删除', 'bad');
  form.innerHTML = formHTML(share || {});
  form.hidden = false;
  const name = $('#fs-name');
  if (name) name.focus();
}

function closeForm(reset) {
  const form = $('#fs-form');
  if (!form) return;
  form.hidden = true;
  if (reset) {
    SHARE_EDIT_ID = null;
    form.innerHTML = formHTML({});
    setFormMsg('');
  }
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

function intOr(value, fallback, min, max) {
  const n = Number(value);
  if (!Number.isFinite(n)) return fallback;
  return Math.max(min, Math.min(max, Math.round(n)));
}

async function saveShare(btn) {
  if (isReadOnly()) return toast(RO_HINT, 'warn');
  const name = String(($('#fs-name') || {}).value || '').trim();
  const path = String(($('#fs-path') || {}).value || '').trim();
  const access = String(($('#fs-access') || {}).value || 'read');
  const archiveDays = intOr(($('#fs-archive-days') || {}).value, 30, 0, 3650);
  const snapKeep = intOr(($('#fs-snapshot-keep') || {}).value, 7, 1, 100);
  const snapHoursRaw = Number(($('#fs-snapshot-hours') || {}).value);
  const snapHours = SNAPSHOT_HOURS.some(([v]) => v === snapHoursRaw) ? snapHoursRaw : 24;
  const bad = formError(name, path);
  if (bad) return setFormMsg(bad, 'bad');
  if (btn) btn.disabled = true;
  setFormMsg('');
  const editing = !!SHARE_EDIT_ID;
  const body = {
    op: editing ? 'update' : 'add', name, path, access,
    archive_days: archiveDays, snapshot_hours: snapHours, snapshot_keep: snapKeep,
  };
  if (editing) body.id = SHARE_EDIT_ID;
  try {
    const d = await postJSON('/api/fileshare/share', body);
    if (Array.isArray(d.shares)) STATE = Object.assign({}, STATE, { shares: d.shares });
    toast(editing ? `已更新共享目录 ${name}` : `已添加共享目录 ${name}`, 'ok');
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
  if (TICK) {
    clearInterval(TICK);
    TICK = null;
  }
}

/* 每秒刷新「下次重试 mm:ss」；任务行本身仍随 5 秒 state 轮询重绘。 */
function tickNextTry() {
  document.querySelectorAll('#fs-sync-list [data-fs-next-try]').forEach((el) => {
    const tryAt = Number(el.dataset.fsNextTry || 0);
    if (!tryAt) return;
    const left = tryAt - Date.now() / 1000;
    el.textContent = left <= 0 ? '即将重试' : fmtCountdown(left);
  });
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
  paintPair();
  paintDevices();
  refresh();
  loadDevices();
  POLL = setInterval(() => { refresh(); loadDevices(); }, POLL_MS);
  TICK = setInterval(() => { tickNextTry(); tickPairLeft(); }, 1000);
  tickNextTry();
  const close = $('#fileshare-close');
  if (close) close.focus();
}

export function closeFileshare() {
  const el = box();
  if (!el) return;
  const confirm = $('#fs-restore-confirm');
  if (confirm) confirm.remove();
  closeSnapshots();
  closeConflicts();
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
  if (e.target.closest('#fs-conflicts-open')) return openConflicts();
  if (e.target.closest('#fs-conflicts-close')) return closeConflicts();
  if (e.target.closest('#fs-conflicts-refresh')) return loadConflicts(true);
  const confAct = e.target.closest('[data-fs-conflict-act]');
  if (confAct) return conflictAction(confAct.dataset.fsConflictAct);
  if (e.target.closest('[data-fs-conflict-copy]')) return copyConflictPath();
  const confRow = e.target.closest('[data-fs-conflict-path]');
  if (confRow) {
    return showConflictDetail(confRow.dataset.fsConflictRoot,
                              confRow.dataset.fsConflictPath);
  }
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
  const ignoreSave = e.target.closest('#fs-sync-ignore-save');
  if (ignoreSave) return saveIgnore(ignoreSave);
  const ignoreOpen = e.target.closest('[data-fs-sync-ignore]');
  if (ignoreOpen) {
    const tid = ignoreOpen.dataset.fsSyncIgnore;
    const task = syncTasks().find((row) => String(row.id) === tid);
    return openIgnoreForm(task || { id: tid });
  }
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
  const edit = e.target.closest('[data-fs-edit]');
  if (edit) return openForm(edit.dataset.fsEdit);
  const snapOpen = e.target.closest('[data-fs-snap-open]');
  if (snapOpen) return openSnapshots(snapOpen.dataset.fsSnapOpen);
  if (e.target.closest('#fs-snap-close')) return closeSnapshots();
  const snapCreate = e.target.closest('#fs-snap-create');
  if (snapCreate) return createSnapshot(snapCreate);
  const snapRestore = e.target.closest('[data-fs-snap-restore]');
  if (snapRestore) {
    return restoreSnapshot(snapRestore.dataset.fsSnapRestore, snapRestore);
  }
  if (e.target.closest('#fs-pair-start')) return startPair(e.target.closest('#fs-pair-start'));
  const deviceRevoke = e.target.closest('[data-fs-revoke]');
  if (deviceRevoke) {
    return revokeDevice(deviceRevoke.dataset.fsRevoke, deviceRevoke.dataset.name,
                        deviceRevoke);
  }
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
  document.addEventListener('input', (e) => {
    if (!fileshareOpen()) return;
    if (e.target && e.target.id === 'fs-conflict-search') {
      CONF.query = e.target.value;
      renderConflicts();
    }
  });
  document.addEventListener('change', (e) => {
    if (!fileshareOpen()) return;
    if (e.target && e.target.id === 'fs-conflict-filter') {
      CONF.filter = e.target.value;
      renderConflicts();
    }
  });
  document.addEventListener('keydown', (e) => {
    if (!fileshareOpen()) return;
    if (e.key === 'Escape') {
      // 顺序：恢复确认层（capture 已处理）→ 内联表单 → 快照面板 → 关窗口
      const syncForm = $('#fs-sync-form');
      if (syncForm && !syncForm.hidden) return closeSyncForm();
      const addForm = $('#fs-form');
      if (addForm && !addForm.hidden) return closeForm(true);
      const snap = $('#fs-snap');
      if (snap && !snap.hidden) return closeSnapshots();
      const conflicts = $('#fs-conflicts');
      if (conflicts && !conflicts.hidden) return closeConflicts();
      return closeFileshare();
    }
    if (e.key === 'Enter' && e.target && e.target.id === 'fs-letter') {
      e.preventDefault();
      const btn = $('[data-fs-mount]');
      if (btn) mount(btn);
    }
  });
}
