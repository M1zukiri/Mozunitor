// 1.2 主页「添加设备」：设备栏下方的入口按钮 + 发现候选选择窗口。
// 候选来自 /api/state 的 mesh.discovery.candidates；连接走 admin+local 的 /api/mesh/connect。
// 面板每 3 秒重绘一次，所以红点状态随轮询自动更新，不需要额外的定时器。
import { esc } from './format.js';
import { authFetch, isReadOnly } from './api.js';
import { toast } from './modal.js';
import { DATA } from './state.js';

const SOURCE_LABEL = { lan: '局域网', tailnet: 'Tailnet', manual: '手动', inbound: '入站' };
const RO_HINT = '只读会话：重新以管理员身份登录后可添加设备';

let REFRESH = null;
let BOUND = false;

function meshOf() {
  return (DATA && DATA.mesh) || null;
}

function connectedIds() {
  const ids = new Set();
  for (const id of Object.keys((DATA && DATA.peers) || {})) ids.add(String(id));
  for (const peer of ((meshOf() || {}).peers || [])) ids.add(String(peer.id || ''));
  return ids;
}

/* 已发现、尚未连接的设备：排除自己、旧配对已连上的节点。 */
export function pendingCandidates() {
  const mesh = meshOf();
  if (!mesh) return [];
  const self = String(((DATA && DATA.node) || {}).id || '');
  const connected = connectedIds();
  return (mesh.discovery && mesh.discovery.candidates || []).filter((c) => {
    const id = String(c.id || '');
    if (!id || id === self || id.startsWith('manual:')) return false;
    return !connected.has(id);
  });
}

export function addDeviceFooter() {
  if (!meshOf()) return '';
  const n = pendingCandidates().length;
  const dot = n
    ? `<span class="dot-badge" aria-label="${n} 台可连接设备" title="${n} 台可连接设备"></span>`
    : '';
  return `<button type="button" class="btn adddev-btn" data-add-device="1"`
    + ` title="发现并连接其他 Mozunitor 节点">`
    + `<span class="adddev-plus" aria-hidden="true">+</span>添加设备${dot}</button>`;
}

function ago(ts) {
  const n = Number(ts);
  if (!n) return '';
  const s = Math.max(0, Math.round(Date.now() / 1000 - n));
  if (s < 60) return `${s}s 前`;
  const m = Math.floor(s / 60);
  return m < 60 ? `${m}m 前` : `${Math.floor(m / 60)}h 前`;
}

function row(cand, connected) {
  const id = String(cand.id || '');
  const source = SOURCE_LABEL[cand.source] || cand.source || '未知';
  const addr = `${cand.ip || '?'}:${cand.port || '?'}`;
  const version = cand.version ? esc(cand.version) : '未知版本';
  const ro = isReadOnly();
  const badge = connected
    ? '<span class="badge badge--ok">已连接</span>'
    : '<span class="badge badge--info">可连接</span>';
  return `<div class="adddev-item" data-adddev-item="${esc(id)}">`
    + `<div class="adddev-main"><div class="adddev-title">`
    + `<strong>${esc(cand.name || id)}</strong>${badge}`
    + `<span class="badge">${esc(source)}</span></div>`
    + `<div class="adddev-meta">${esc(addr)} · ${version}`
    + `${cand.last_seen ? ' · ' + ago(cand.last_seen) + '发现' : ''}</div></div>`
    + `<button type="button" class="btn btn-sm" data-adddev-connect="${esc(id)}"`
    + `${ro ? ` disabled title="${RO_HINT}"` : ''}>${connected ? '重新认证' : '连接'}</button>`
    + `</div>`;
}

function bodyHTML() {
  const mesh = meshOf();
  if (!mesh) {
    return '<div class="empty">当前面板没有节点互联数据（需要 1.2.0 后端）。</div>';
  }
  const ro = isReadOnly();
  const parts = [];
  if (!mesh.account) {
    parts.push('<div class="warnrow">还没有节点账号。先在「设置 → 账号与节点」创建账号'
      + '（两台设备必须用同一用户名与口令），再回来添加设备。</div>');
    parts.push('<div class="adddev-actions"><button type="button" class="btn"'
      + ` data-adddev-account="1"${ro ? ` disabled title="${RO_HINT}"` : ''}>去创建设备账号</button></div>`);
  } else if (mesh.enabled === false) {
    parts.push('<div class="warnrow">节点互通未启用：先在「设置 → 安全」开启网络入口（HTTPS），'
      + '并确认绑定的是局域网或 Tailnet 地址。</div>');
  }
  const candidates = (mesh.discovery && mesh.discovery.candidates) || [];
  const connected = connectedIds();
  const self = String(((DATA && DATA.node) || {}).id || '');
  const visible = candidates.filter((c) => {
    const id = String(c.id || '');
    return id && id !== self && !id.startsWith('manual:');
  });
  parts.push(`<h3 class="sec">发现的设备 <span class="count" id="adddev-count">`
    + `${visible.length}</span></h3>`);
  if (!visible.length) {
    parts.push('<div class="empty">暂未发现其他设备。确认两端网络入口已开启、处于同一局域网/Tailnet，'
      + '或用下方手动添加。</div>');
  } else {
    parts.push('<div class="adddev-list">'
      + visible.map((c) => row(c, connected.has(String(c.id)))).join('') + '</div>');
  }
  parts.push('<h3 class="sec">手动添加</h3>'
    + '<div class="adddev-manual"><input id="adddev-addr" type="text" spellcheck="false"'
    + ' placeholder="IP:端口，例如 100.x.x.x:8443">'
    + `<button type="button" class="btn" data-adddev-manual="1"`
    + `${ro ? ` disabled title="${RO_HINT}"` : ''}>连接</button></div>`
    + '<p class="hint">两端必须使用同一用户名与同口令；只有控制级口令才能建立服务隧道。'
    + '连接成功后设备会出现在主页设备栏。</p>'
    + '<p class="adddev-msg" id="adddev-msg" role="status"></p>');
  return parts.join('');
}

function box() {
  return document.querySelector('#add-device');
}

function render() {
  const body = document.querySelector('#adddev-body');
  if (body) body.innerHTML = bodyHTML();
}

export function openAddDevice() {
  const el = box();
  if (!el) return;
  render();
  el.classList.remove('hidden');
  el.hidden = false;
  const addr = document.querySelector('#adddev-addr');
  if (addr) addr.focus();
}

export function closeAddDevice() {
  const el = box();
  if (!el) return;
  el.classList.add('hidden');
  el.hidden = true;
}

function setMsg(text, tone) {
  const el = document.querySelector('#adddev-msg');
  if (!el) return;
  el.textContent = text || '';
  el.dataset.tone = tone || '';
}

async function connect(ip, port, btn) {
  if (!ip || !port) {
    setMsg('地址需要写成 IP:端口，例如 100.x.x.x:8443', 'bad');
    return;
  }
  if (isReadOnly()) {
    setMsg(RO_HINT, 'bad');
    return;
  }
  const label = btn ? btn.textContent : '';
  if (btn) {
    btn.disabled = true;
    btn.textContent = '连接中…';
  }
  setMsg(`正在连接 ${ip}:${port}…`, '');
  try {
    const r = await authFetch('/api/mesh/connect', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ip, port: Number(port) }),
    });
    const d = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(d.error || `HTTP ${r.status}`);
    const name = (d.peer && d.peer.name) || ip;
    const scope = (d.peer && d.peer.scope) === 'write' ? '控制' : '只读';
    setMsg(`已连接 ${name}（${scope}）。设备快照会在下一轮轮询后出现在主页。`, 'ok');
    toast(`已添加设备 ${name}（${scope}）`, 'ok');
    if (REFRESH) await REFRESH();
    render();
  } catch (e) {
    setMsg(`连接失败：${e}`, 'bad');
    if (btn) {
      btn.disabled = false;
      btn.textContent = label;
    }
  }
}

async function manual(btn) {
  const input = document.querySelector('#adddev-addr');
  const raw = String((input && input.value) || '').trim();
  const m = raw.match(/^\[?([0-9a-fA-F:.]+?)\]?:(\d{1,5})$/);
  if (!m) {
    setMsg('手动地址格式应为 IP:端口，例如 192.168.1.20:8443', 'bad');
    return;
  }
  await connect(m[1], m[2], btn);
}

function onClick(e) {
  if (e.target.closest('[data-add-device]')) {
    e.preventDefault();
    return openAddDevice();
  }
  if (e.target.closest('#adddev-close') || e.target === box()) {
    return closeAddDevice();
  }
  if (e.target.closest('[data-adddev-account]')) {
    closeAddDevice();
    document.dispatchEvent(new CustomEvent('mozu:open-account'));
    return;
  }
  const conn = e.target.closest('[data-adddev-connect]');
  if (conn) {
    const id = conn.dataset.adddevConnect;
    const mesh = meshOf();
    const cand = ((mesh && mesh.discovery && mesh.discovery.candidates) || [])
      .find((c) => String(c.id) === String(id));
    if (cand) return connect(cand.ip, cand.port, conn);
    return setMsg('该设备已从发现列表消失，请刷新后重试', 'bad');
  }
  const man = e.target.closest('[data-adddev-manual]');
  if (man) return manual(man);
}

export function bindAddDevice(refresh) {
  REFRESH = refresh || null;
  if (BOUND) return;
  BOUND = true;
  document.addEventListener('click', onClick);
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && box() && !box().classList.contains('hidden')) {
      closeAddDevice();
    }
  });
}
