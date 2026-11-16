// 1.2 节点互联：设置页「账号与节点」段 —— 账号、发现候选、已连接节点、手动添加、隧道端口。
// 数据取自 /api/state 的 mesh 段（结构见 temp/INTERFACES-1.2.md §B）；写操作只走本机管理员通道
// （admin + local + CSRF）：/api/account、/api/mesh/connect|forget|port。
import { esc } from './format.js';
import { authFetch, isReadOnly } from './api.js';
import { toast } from './modal.js';
import { DATA } from './state.js';

const RO_HINT = '只读会话：重新以管理员身份登录后可操作';

const SCOPE_LABEL = { read: '只读', write: '控制' };
const SOURCE_LABEL = { lan: '局域网', tailnet: 'Tailnet', manual: '手动', inbound: '入站' };
const TUNNEL_LABEL = {
  starting: '启动中', listening: '监听中', error: '错误', stopped: '已停止',
  up: '在线', connecting: '连接中', down: '断开', idle: '空闲',
};

/* app.js 传入：写操作成功后拉一轮状态并重绘设置页（3 秒轮询也会收敛，这里只是让结果立刻可见）。 */
let REPAINT = null;
let BOUND = false;

export function bindMeshEvents(repaint) {
  REPAINT = repaint || null;
  if (BOUND) return;
  BOUND = true;
  document.addEventListener('click', onMeshClick);
}

function repaint() {
  if (REPAINT) REPAINT();
}

function meshOf() {
  return (DATA && DATA.mesh) || null;
}

/* 秒级时间戳 → 「多久以前」；候选与节点的 last_seen 都是 epoch 秒。 */
function agoTs(ts) {
  const n = Number(ts);
  if (!n) return '—';
  const s = Math.max(0, Math.round(Date.now() / 1000 - n));
  if (s < 60) return `${s}s 前`;
  const m = Math.floor(s / 60);
  return m < 60 ? `${m}m 前` : `${Math.floor(m / 60)}h 前`;
}

/* 指纹只露前 16 位，完整值进 title —— 面板不复制凭据，但钉住的指纹要能核对。 */
function shortFp(fp) {
  const raw = String(fp || '');
  const hex = raw.replace(/[^0-9a-f]/gi, '');
  if (!hex) return raw || '—';
  return hex.slice(0, 16).match(/.{1,4}/g).join(' ');
}

function fpCell(fp) {
  if (!fp) return '<span class="badge badge--warning">未钉住</span>';
  return `<span class="badge badge--info" title="${esc(fp)}">已钉住</span>`
    + `<span class="pref-note" title="${esc(fp)}">${esc(shortFp(fp))}</span>`;
}

function scopeBadge(scope) {
  const ro = scope !== 'write';
  return `<span class="badge badge--${ro ? 'warning' : 'ok'}">${esc(SCOPE_LABEL[scope] || scope || '—')}</span>`;
}

function disAttr(disabled) {
  return disabled ? ` disabled title="${RO_HINT}"` : '';
}

/* ---------------------------------------------------------------- 账号 */

function accountSection(m, ro) {
  const created = !!m.account;
  return `<h3 class="sec">账号</h3>
    <p class="hint">用户名（≥8 位）派生只读密钥，口令（≥8 位）派生控制密钥；两者都当成密钥保管，不是公开标识。
    ${created ? '轮换后其他节点需要重新认证。' : '未创建账号时 mesh 互通关闭，创建后自动启用。'}</p>
    <div class="pref-list">
      <label class="pref-row"><span class="pref-name">用户名</span>
        <input type="text" class="wide" data-acct="user" autocomplete="username"
               placeholder="至少 8 位，不含空白"${disAttr(ro)}></label>
      <label class="pref-row"><span class="pref-name">口令</span>
        <input type="password" class="wide" data-acct="pass" autocomplete="new-password"
               placeholder="至少 8 位"${disAttr(ro)}></label>
    </div>
    <div class="mesh-acts">
      ${created ? '<span class="badge badge--info">账号已创建</span>'
        : '<span class="badge badge--warning">未创建账号</span>'}
      <button type="button" data-account-save="1"${disAttr(ro)}>${created ? '轮换账号' : '创建账号'}</button>
    </div>`;
}

/* ---------------------------------------------------------------- 发现候选 */

function candidateRows(list) {
  return list.map((c) => {
    const ip = c.ip || '';
    const port = c.port || '';
    const addr = ip && port ? `${ip}:${port}` : (ip || '—');
    return `<tr>
      <td class="nm">${esc(c.name || c.id || '未命名')}</td>
      <td class="dim">${esc(SOURCE_LABEL[c.source] || c.source || '—')}</td>
      <td class="dim">${esc(addr)}</td>
      <td class="dim">${esc(c.version || '—')}</td>
      <td class="dim">${esc(agoTs(c.last_seen))}</td>
      <td class="act">${ip && port
        ? `<button class="ghost" type="button" data-mesh-connect-ip="${esc(ip)}"`
          + ` data-mesh-connect-port="${esc(port)}">连接</button>` : ''}</td>
    </tr>`;
  }).join('');
}

function discoverySection(m) {
  const d = m.discovery || {};
  const list = d.candidates || [];
  const body = !d.enabled
    ? '<div class="empty">节点发现未启用：需要先开启网络入口（HTTPS）并绑定局域网/Tailnet 地址。</div>'
    : (list.length
      ? `<div class="tw"><table class="mdl mesh-table"><thead><tr>
           <th>名称</th><th>来源</th><th>地址</th><th>版本</th><th>最近</th><th></th>
         </tr></thead><tbody>${candidateRows(list)}</tbody></table></div>`
      : '<div class="empty">还没有发现候选：同一局域网的节点每 10 秒广播一次，也可在下面手动添加。</div>');
  const meta = d.enabled ? `<p class="hint">UDP 端口 ${esc(d.port || '—')}；候选不等于已连接，认证通过后才进入节点列表。</p>` : '';
  return `<h3 class="sec">发现的节点</h3>${meta}${body}`;
}

/* ---------------------------------------------------------------- 已连接节点 */

function peerRows(list) {
  const ro = isReadOnly();
  return list.map((p) => {
    const state = p.online
      ? `在线 · ${esc(agoTs(p.last_seen))}`
      : `离线 · ${esc(p.last_error || agoTs(p.last_seen))}`;
    return `<tr>
      <td class="nm">${esc(p.name || p.id || '—')}</td>
      <td class="dim">${esc(SOURCE_LABEL[p.source] || p.source || '—')}</td>
      <td>${scopeBadge(p.scope)}</td>
      <td class="num">${p.online ? (p.latency_ms != null ? `${Math.round(p.latency_ms)} ms` : '—') : '离线'}</td>
      <td>${fpCell(p.fingerprint)}</td>
      <td class="dim">${state}</td>
      <td class="act"><button class="ghost" type="button" data-mesh-forget="${esc(p.id)}"${disAttr(ro)}>忘记</button></td>
    </tr>`;
  }).join('');
}

function peersSection(m) {
  const list = m.peers || [];
  const body = list.length
    ? `<div class="tw"><table class="mdl mesh-table"><thead><tr>
         <th>名称</th><th>来源</th><th>权限</th><th>延迟</th><th>指纹</th><th>状态</th><th></th>
       </tr></thead><tbody>${peerRows(list)}</tbody></table></div>`
    : '<div class="empty">还没有已连接的节点。</div>';
  return `<h3 class="sec">已连接节点</h3>${body}`;
}

/* ---------------------------------------------------------------- 手动添加 */

function manualSection(ro) {
  return `<h3 class="sec">手动添加节点</h3>
    <p class="hint">发现被防火墙挡住时直接填对端地址（ip:port，端口取对端网络入口端口）。</p>
    <div class="pref-list">
      <label class="pref-row"><span class="pref-name">地址</span>
        <input type="text" class="wide" data-mesh-manual placeholder="192.168.1.20:8443"
               autocapitalize="off" spellcheck="false"${disAttr(ro)}></label>
    </div>
    <div class="mesh-acts">
      <button type="button" data-mesh-add="1"${disAttr(ro)}>添加并认证</button>
    </div>`;
}

/* ---------------------------------------------------------------- 隧道端口 */

function tunnelRows(list) {
  const ro = isReadOnly();
  return list.map((t) => {
    const state = TUNNEL_LABEL[t.state] || t.state || '—';
    // 后端对「整节点不可达」也给一条 service 为空的状态行：它没有可改的端口
    const editable = !!t.service;
    const defPort = t.default_port != null ? t.default_port : '—';
    const local = t.local_port == null ? '' : t.local_port;
    const portCell = editable
      ? `<input class="mesh-port" type="number" min="1024" max="65535" step="1"
            data-mesh-port value="${esc(local)}" placeholder="默认"${disAttr(ro)}>`
      : '—';
    const saveCell = editable
      ? `<button class="ghost" type="button" data-mesh-port-save="1"
            data-peer="${esc(t.peer || '')}" data-service="${esc(t.service || '')}"${disAttr(ro)}>保存</button>`
      : '';
    return `<tr>
      <td class="nm">${esc(t.peer || '—')}</td>
      <td class="dim">${esc(t.service || '—')}</td>
      <td class="num">${esc(defPort)}</td>
      <td>${portCell}</td>
      <td class="dim">${esc(state)}${t.connections ? ` · ${esc(t.connections)} 连接` : ''}</td>
      <td class="dim">${esc(t.last_error || '')}</td>
      <td class="act">${saveCell}</td>
    </tr>`;
  }).join('');
}

function tunnelsSection(m) {
  const list = m.tunnels || [];
  const body = list.length
    ? `<p class="hint">本地端口留空 = 用默认端口（占用时自动顺延）；覆盖后由后端巡检在 5 秒内重绑。</p>
       <div class="tw"><table class="mdl mesh-table"><thead><tr>
         <th>节点</th><th>服务</th><th>默认端口</th><th>本地端口</th><th>状态</th><th>错误</th><th></th>
       </tr></thead><tbody>${tunnelRows(list)}</tbody></table></div>`
    : '<div class="empty">没有隧道端口：先连接节点，且对端服务需要声明 mesh.expose=true。</div>';
  return `<h3 class="sec">隧道端口</h3>${body}`;
}

/* ---------------------------------------------------------------- 段渲染 */

export function meshSection() {
  const m = meshOf();
  if (!m) return '<div class="empty">当前后端没有下发 mesh 段（1.2 以下版本）。</div>';
  const ro = isReadOnly();
  // enabled 是「账号 + 网络入口」的合成结果：缺哪一样都要说清，不能只说「未启用」。
  const head = m.enabled
    ? '<p class="hint">节点互通已启用：发现靠局域网/Tailnet 广播，认证用账号派生的证明，隧道只绑 127.0.0.1。</p>'
    : (m.account
      ? '<p class="hint">账号已创建，但节点互通未启用：先在「安全」段开启网络入口（HTTPS）并绑定局域网/Tailnet 地址。</p>'
      : '<p class="hint">节点互通未启用：还没有账号。创建账号后 mesh 自动启用，这里不会静默失败。</p>');
  return head
    + accountSection(m, ro)
    + discoverySection(m)
    + peersSection(m)
    + manualSection(ro)
    + tunnelsSection(m);
}

/* ---------------------------------------------------------------- 写操作 */

async function postJSON(url, body) {
  const r = await authFetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body || {}),
  });
  const d = await r.json().catch(() => ({}));
  if (!r.ok || d.ok === false) throw new Error(d.error || ('HTTP ' + r.status));
  return d;
}

/* 手动输入的 ip:port：IPv6 用最后一个冒号切，方括号可有可无。 */
function parseHostPort(raw) {
  const s = String(raw || '').trim();
  const i = s.lastIndexOf(':');
  if (i <= 0) return null;
  const host = s.slice(0, i).replace(/^\[/, '').replace(/\]$/, '');
  const port = Number(s.slice(i + 1));
  if (!host || !Number.isFinite(port) || port < 1 || port > 65535) return null;
  return { host, port };
}

function requireWrite() {
  if (!isReadOnly()) return true;
  toast(RO_HINT, 'warn');
  return false;
}

async function saveAccount(btn) {
  if (!requireWrite()) return;
  const user = ((document.querySelector('[data-acct="user"]') || {}).value || '').trim();
  const pass = (document.querySelector('[data-acct="pass"]') || {}).value || '';
  if (user.length < 8) return toast('用户名至少 8 位（不含空白）', 'warn');
  if (/\s/.test(user)) return toast('用户名不能含空白字符', 'warn');
  if (pass.length < 8) return toast('口令至少 8 位', 'warn');
  const created = !!(meshOf() && meshOf().account);
  if (btn) btn.disabled = true;
  try {
    await postJSON('/api/account', { username: user, password: pass });
    toast(created ? '账号已轮换，其他节点需要重新认证' : '账号已创建，mesh 互通启用', 'ok');
    repaint();
  } catch (e) {
    toast(`账号保存失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

async function connectCandidate(ip, port, btn) {
  if (!requireWrite()) return;
  if (btn) btn.disabled = true;
  try {
    await postJSON('/api/mesh/connect', { ip, port: Number(port) });
    toast('已发起认证，结果看已连接节点列表', 'ok');
    repaint();
  } catch (e) {
    toast(`连接失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

async function addManual(btn) {
  if (!requireWrite()) return;
  const raw = (document.querySelector('[data-mesh-manual]') || {}).value || '';
  const hp = parseHostPort(raw);
  if (!hp) return toast('请填 ip:port，例如 192.168.1.20:8443', 'warn');
  await connectCandidate(hp.host, hp.port, btn);
}

async function forgetPeer(id, btn) {
  if (!requireWrite()) return;
  if (btn) btn.disabled = true;
  try {
    await postJSON('/api/mesh/forget', { id });
    toast('已忘记该节点：下次连接会重新记录指纹', 'ok');
    repaint();
  } catch (e) {
    toast(`忘记节点失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

async function savePort(btn) {
  if (!requireWrite()) return;
  const row = btn.closest('tr');
  const input = row && row.querySelector('[data-mesh-port]');
  const raw = input ? String(input.value || '').trim() : '';
  let port = null;
  if (raw) {
    port = Number(raw);
    if (!Number.isFinite(port) || port < 1024 || port > 65535) {
      return toast('本地端口需在 1024–65535，留空回默认', 'warn');
    }
  }
  if (btn) btn.disabled = true;
  try {
    await postJSON('/api/mesh/port', {
      peer: btn.dataset.peer || '', service: btn.dataset.service || '', port,
    });
    toast(port == null ? '已回默认端口' : `本地端口改为 ${port}`, 'ok');
    repaint();
  } catch (e) {
    toast(`端口保存失败：${e}`, 'bad');
    if (btn) btn.disabled = false;
  }
}

function onMeshClick(e) {
  const acct = e.target.closest('[data-account-save]');
  if (acct) return saveAccount(acct);
  const conn = e.target.closest('[data-mesh-connect-ip]');
  if (conn) return connectCandidate(conn.dataset.meshConnectIp, conn.dataset.meshConnectPort, conn);
  const add = e.target.closest('[data-mesh-add]');
  if (add) return addManual(add);
  const forget = e.target.closest('[data-mesh-forget]');
  if (forget) return forgetPeer(forget.dataset.meshForget, forget);
  const port = e.target.closest('[data-mesh-port-save]');
  if (port) return savePort(port);
}
