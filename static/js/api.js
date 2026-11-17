// 1.1.0 会话层：不再有 token URL / localStorage token。
// 登录或壳内 launch token 换 HttpOnly 会话；写请求带 CSRF 头。
// 401 必须原样交回调用方（poll 的 401 分支负责弹登录层）。

export const IS_LOOPBACK = ['127.0.0.1', 'localhost', '::1', '[::1]'].includes(location.hostname);

export const SESSION = { scope: '', csrf: '', node: null, version: '', setup_done: false };

/* 壳内 launch token 只留在本页内存，用于会话过期后静默续期；不写 localStorage/URL。 */
let LAUNCH_TOKEN = '';
let RENEWING = null;

export function sessionInfo() { return SESSION; }

/* 只读会话：用户名对、口令留空登录得到 scope=read；写类控件据此禁用。 */
export function isReadOnly() { return SESSION.scope === 'read'; }

export function setSession(data) {
  Object.assign(SESSION, data || {});
  return SESSION;
}

function isSafe(method) {
  return ['GET', 'HEAD', 'OPTIONS'].includes(String(method || 'GET').toUpperCase());
}

/* 所有请求统一从这里走：带 Cookie；写请求自动补 CSRF 头。 */
export async function apiFetch(url, opt) {
  opt = opt || {};
  const method = String(opt.method || 'GET').toUpperCase();
  const headers = Object.assign({}, opt.headers || {});
  if (!isSafe(method) && SESSION.csrf) headers['X-Mozunitor-CSRF'] = SESSION.csrf;
  return fetch(url, Object.assign({ credentials: 'same-origin' }, opt, { method, headers }));
}

/* 兼容旧调用名：1.1.0 起不再有 token 头。 */
export function authHeaders() {
  return {};
}

/* 兼容旧调用名：验收脚本与 board/side 仍用 authFetch。
   401 先尝试用壳 launch token 静默续期（会话 TTL 30 分钟，托盘窗口不该因此弹登录）。 */
export async function authFetch(url, opt) {
  let r = await apiFetch(url, opt);
  if (r.status === 401 && LAUNCH_TOKEN) {
    const ok = await renewSession();
    if (ok) r = await apiFetch(url, opt);
  }
  return r;
}

async function launchSession(token) {
  const r = await apiFetch('/api/session/launch', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ token }),
  });
  if (!r.ok) return false;
  setSession(await readJSON(r));
  return true;
}

async function renewSession() {
  if (!LAUNCH_TOKEN) return false;
  if (RENEWING) return RENEWING;
  RENEWING = (async () => {
    const ok = await launchSession(LAUNCH_TOKEN);
    if (!ok) LAUNCH_TOKEN = '';
    return ok;
  })().finally(() => { RENEWING = null; });
  return RENEWING;
}

async function readJSON(r) {
  try { return await r.json(); } catch (e) { return {}; }
}

/* 启动流程：带 launch 片段 → 壳会话；否则读 /api/session；都不是则交给登录层。 */
export async function bootstrap() {
  let launch = '';
  const m = (location.hash || '').match(/[#&]launch=([^&]+)/);
  if (m) {
    launch = decodeURIComponent(m[1]);
    try {
      history.replaceState(null, '', location.pathname + location.search);
    } catch (e) { /* 老浏览器不支持就算了 */ }
  }
  let status = null;
  try {
    const r = await fetch('/api/setup/status', { credentials: 'same-origin' });
    if (r.ok) status = await readJSON(r);
  } catch (e) { /* 非本地入口读不到，按需要登录处理 */ }
  const needsSetup = !!(status && status.needs_setup);

  if (launch) {
    LAUNCH_TOKEN = launch;
    if (await launchSession(launch)) {
      return { needsSetup, session: SESSION, status, launch };
    }
    LAUNCH_TOKEN = '';
  }
  const r = await apiFetch('/api/session');
  if (r.ok) {
    setSession(await readJSON(r));
    return { needsSetup, session: SESSION, status, launch };
  }
  return { needsSetup, session: null, status, launch };
}

/* 登录：用户名 + 口令 → admin（本机控制）；只有用户名（口令留空）→ read；
   只给口令 → 1.1 旧路径（admin）。用户名不当公开标识，只用于派生只读密钥。 */
export async function login(username, password) {
  const user = String(username || '').trim();
  const body = { password: String(password || '') };
  if (user) body.username = user;
  const r = await apiFetch('/api/session/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  const d = await readJSON(r);
  if (!r.ok || !d.ok) return { ok: false, error: d.error || '用户名或口令不正确', status: r.status };
  setSession(d);
  return { ok: true, session: SESSION };
}

export async function completeSetup(username, password) {
  const r = await apiFetch('/api/setup/complete', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: String(username || '').trim(), password: String(password || '') }),
  });
  const d = await readJSON(r);
  if (!r.ok || !d.ok) return { ok: false, error: d.error || '初始化失败', status: r.status };
  setSession(d);
  return { ok: true, session: SESSION };
}

export async function logout() {
  await apiFetch('/api/session/logout', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' });
  Object.assign(SESSION, { scope: '', csrf: '' });
}

/* 验收脚本在页面里发请求用；不是业务入口。 */
window.__mozunitor = Object.assign(window.__mozunitor || {}, {
  authFetch, apiFetch, bootstrap, login, completeSetup, sessionInfo, isReadOnly,
});
