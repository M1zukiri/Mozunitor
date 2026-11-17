// 入口：轮询 /api/state，统一调度状态条、警告条、置顶区、分组卡片与详情右栏；
// 全局事件委托也在这里，模块之间不互相挂监听。
import { esc, fmtMs, fmtDur } from './js/format.js';
import {
  authFetch, IS_LOOPBACK, bootstrap, login as apiLogin, completeSetup, isReadOnly,
} from './js/api.js';
import {
  askConfirm, bindConfirm, confirmOpen, settleConfirm,
  showGate, hideGate, gateMsg, clearGateMsg, toast,
  SETUP, setSetup,
} from './js/modal.js';
import {
  POLL_MS, NARROW, DATA, OFFLINE, SEL, INFLIGHT,
  setData, setOffline, currentItem,
  localItems, downNames, peerStale, tierOf, itemBad,
  pins, togglePin, unpin, setGlobalCardPref, resetGlobalCardPrefs,
  mobileHideOptional, setMobileHideOptional, TIER_ORDER,
  storeCollapse, resetServiceCardPref, setServiceCardPref,
} from './js/state.js';
import {
  renderBoard, renderPinned, markSelected,
} from './js/board.js';
import {
  renderSide, sideOpen, sideClose, saveParams,
} from './js/side.js';
import { loadPane, renderSections, isPaneOp, tickCountdowns } from './js/ops.js';
import {
  openSettings, closeSettings, settingsOpen, renderSettings, savePanel,
} from './js/settings.js';
import {
  doStop, doRestart, doLaunch, runOp, openExternal,
} from './js/actions.js';
import { bindMeshEvents } from './js/mesh.js';
import { bindAddDevice } from './js/adddevice.js';
import { bindFileshare, fileshareOpen, closeFileshare } from './js/fileshare.js';

const $ = (s) => document.querySelector(s);
const coreIssues = (d) => localItems(d).filter((it) => tierOf(it) === 'core' && itemBad(it));
const normalIssues = (d) => localItems(d).filter((it) => tierOf(it) === 'normal' && itemBad(it));

/* ------------------------------------------------------------------ 顶栏 */

function renderStatus(d) {
  const node = (d && d.node) || {};
  const peers = Object.values((d && d.peers) || {});
  const online = peers.filter((p) => p.online).length;
  $('#status-node').textContent = node.name || '—';
  const core = coreIssues(d).length;
  const normal = normalIssues(d).length;
  const setStat = (id, text, tone) => {
    const el = $(id);
    if (!el) return;
    el.textContent = text;
    el.dataset.tone = tone || '';
  };
  setStat('#stat-core', `核心异常 ${core}`, core ? 'bad' : 'muted');
  setStat('#stat-normal', `常驻异常 ${normal}`, normal ? 'warn' : 'muted');
  setStat('#stat-peers', `对端 ${online}/${peers.length}`, peers.length && online < peers.length ? 'bad' : 'muted');
  const stamp = $('#stamp');
  if (stamp) stamp.textContent = ((d && d.server_time) || '').slice(11, 19) || '—';
  // 只读会话（用户名对、口令留空）：顶栏挂一枚常驻标记，写按钮同步置灰。
  const scopeEl = $('#stat-scope');
  if (scopeEl) {
    const ro = isReadOnly();
    scopeEl.classList.toggle('hidden', !ro);
    scopeEl.title = ro ? '只读会话：写操作已禁用，用用户名 + 口令重新登录可恢复' : '';
  }
  const bar = $('#statusbar');
  if (bar) bar.classList.toggle('offline', OFFLINE);
}

/* ------------------------------------------------------------------ 品牌标识 */

/* 页头品牌标识：框内瞳孔按异常状态变色（核心红 / 常驻黄 / 正常绿）。 */
function renderBrand(d) {
  const mark = $('#brand-mark');
  const btn = $('#brand');
  if (!mark || !btn) return;
  const core = coreIssues(d).length;
  const normal = normalIssues(d).length;
  mark.dataset.state = core ? 'bad' : normal ? 'warn' : 'ok';
  btn.classList.toggle('has-issues', core + normal > 0);
  btn.title = core + normal
    ? `核心异常 ${core} 项 · 常驻异常 ${normal} 项 · 双击定位`
    : '所有服务正常';
}

/* 双击图标：按「核心 → 常驻」的顺序循环定位到异常服务所在行。 */
function anomalyList(d) {
  const local = localItems(d);
  return [
    ...local.filter((it) => tierOf(it) === 'core' && itemBad(it)),
    ...local.filter((it) => tierOf(it) === 'normal' && itemBad(it)),
  ];
}

let anomalySeq = 0;

function jumpToAnomaly() {
  const list = anomalyList(DATA);
  if (!list.length) return;
  const it = list[anomalySeq % list.length];
  anomalySeq = (anomalySeq + 1) % list.length;
  const selfId = (DATA.node && DATA.node.id) || 'self';
  const machine = [...document.querySelectorAll('#board .machine')]
    .find((m) => m.dataset.machine === selfId);
  if (!machine) return;
  const group = machine.querySelector(`.tier-group[data-tier="${tierOf(it)}"]`);
  if (!group) return;
  const body = group.querySelector('.tier-body');
  if (body && body.hidden) group.querySelector('.tier-head')?.click();
  const row = group.querySelector(`article.svc[data-sid="${it.id}"], .tile[data-sid="${it.id}"]`);
  if (!row) return;
  row.scrollIntoView({ block: 'center', behavior: 'smooth' });
  row.classList.add('jump');
  setTimeout(() => row.classList.remove('jump'), 1600);
}

/* ------------------------------------------------------------------ 警告条 */

/* 只放「整体状态」这一级：核心异常红色、常驻异常合并为琥珀一行、对端问题单列。
   服务级的细节留在卡片与详情里；最多两行，其余合并计数。 */
function renderWarnings(d) {
  const box = $('#warnings');
  if (!box) return;
  const rows = [];
  if (isReadOnly()) {
    rows.push(['warn', 'READ_ONLY', '只读会话',
      '重启 / 终止 / 写参数 / 设置提交已禁用；用用户名 + 口令重新登录可恢复。']);
  }
  if (OFFLINE) {
    rows.push(['bad', 'BACKEND_DOWN', '后端不可达',
      '页面保留最后一次成功快照，判据可能已过期；控制按钮当前会失败。']);
  }
  const lm = d && d.local_meta;
  if (lm && lm.error) rows.push(['bad', 'COLLECT_LOCAL', '本机采集失败', String(lm.error)]);

  const local = localItems(d);
  const core = local.filter((it) => tierOf(it) === 'core');
  const normal = local.filter((it) => tierOf(it) === 'normal');
  const kaInv = core.filter((it) => it.keepalive && it.keepalive.invalid);
  const kaPaused = core.filter((it) => it.keepalive && it.keepalive.paused && !it.keepalive.invalid);
  const coreDown = core.filter((it) => it.status === 'down');
  const coreDeps = core.filter((it) => (it.deps_broken || []).length);
  if (kaInv.length) {
    rows.push(['bad', 'KEEPALIVE_INVALID', `核心保活不可用 ${kaInv.length} 项`,
      kaInv.map((it) => `${it.name}：${it.keepalive.invalid}`).join('；')]);
  }
  if (kaPaused.length) {
    rows.push(['bad', 'KEEPALIVE_PAUSED', `核心保活暂停 ${kaPaused.length} 项`,
      kaPaused.map((it) => `${it.name}${it.keepalive.last_error ? '：' + it.keepalive.last_error : ''}`)
        .join('；')]);
  }
  if (coreDown.length) {
    rows.push(['bad', 'CORE_DOWN', `核心服务不可达 ${coreDown.length} 项`,
      coreDown.slice(0, 4).map((it) => it.name).join(' / ')
      + (coreDown.length > 4 ? ' 等' : '')]);
  }
  if (coreDeps.length) {
    rows.push(['bad', 'CORE_DEP_BROKEN', `核心依赖中断 ${coreDeps.length} 处`,
      coreDeps.slice(0, 4).map((it) => it.name).join(' / ')
      + (coreDeps.length > 4 ? ' 等' : '')]);
  }
  const nDown = normal.filter((it) => it.status === 'down');
  const nDeps = normal.filter((it) => (it.deps_broken || []).length);
  const nPaused = normal.filter((it) => it.keepalive && (it.keepalive.paused || it.keepalive.invalid));
  if (nDown.length || nDeps.length || nPaused.length) {
    const bits = [];
    if (nDown.length) bits.push(`${nDown.length} 项不可达`);
    if (nDeps.length) bits.push(`${nDeps.length} 处依赖中断`);
    if (nPaused.length) bits.push(`${nPaused.length} 项保活暂停`);
    const names = nDown.slice(0, 4).map((it) => it.name).join(' / ');
    rows.push(['warn', 'NORMAL_ISSUES', `常驻异常 ${bits.join(' · ')}`,
      names + (nDown.length > 4 ? ' 等' : '')]);
  }
  const offlinePeers = Object.keys((d && d.peers) || {})
    .filter((k) => !(d.peers[k] || {}).online);
  if (offlinePeers.length) {
    rows.push(['bad', 'PEER_OFFLINE', `对端 ${offlinePeers.join(' / ')} 离线`,
      '该机器显示的是最后一次快照，判据可能已过期。']);
  }
  const stale = peerStale(d);
  if (stale.length) rows.push(['warn', 'PEER_STALE', '对端快照偏旧', stale.join(' / ')]);

  const shown = rows.slice(0, 2);
  if (rows.length > 2) {
    shown[1] = [shown[1][0], shown[1][1], shown[1][2],
      `${shown[1][3]}；另有 ${rows.length - 2} 项提示`];
  }
  box.innerHTML = shown.map(([tone, code, title, msg]) =>
    `<div class="warning${tone === 'warn' ? ' warning--advisory' : ''}">`
    + `<span class="warning-code">${esc(code)}</span>`
    + `<strong>${esc(title)}</strong><span>${esc(msg)}</span></div>`).join('');
}

/* ------------------------------------------------------------------ 渲染 */

function render(d) {
  setData(d);
  setOffline(false);
  renderStatus(d);
  renderBrand(d);
  renderWarnings(d);
  renderPinned(d);
  renderBoard(d);
  const count = $('#board-count');
  if (count) {
    const peers = Object.values((d && d.peers) || {});
    const online = peers.filter((p) => p.online).length;
    const local = localItems(d, true);
    const up = local.filter((it) => it.status === 'up').length;
    const bad = local.filter((it) => itemBad(it)).length;
    count.innerHTML = `设备 <b>${1 + online}/${1 + peers.length}</b>`
      + ` · 服务 <b>${up}/${local.length}</b>`
      + ` · 异常 <b${bad ? ' class="hot"' : ''}>${bad}</b>`;
  }
  renderSide();
  // 声明了 refresh:"poll" 的面板随轮询局部刷新 —— 只换它的内层容器，侧边栏滚动位置不丢。
  if (SEL) {
    const it = currentItem();
    for (const op of ((it && it.ops) || [])) {
      if (op.refresh === 'poll' && isPaneOp(op)) {
        const box = document.querySelector(`#side-panes [data-pane="${op.id}"]`);
        if (box && box.querySelector('.op-live')) loadPane(box, op);
      }
    }
  }
}

/* 轮询失败时保留上一份快照（数据仍可读），但把「这是旧数据」说到明处。 */
function setOfflineView() {
  setOffline(true);
  const bar = $('#statusbar');
  if (bar) bar.classList.add('offline');
  renderWarnings(DATA);
  if (!DATA) {
    const board = $('#board');
    if (board) board.innerHTML = '<div class="empty">无法连接 Mozunitor 后端</div>';
    const count = $('#board-count');
    if (count) count.textContent = '无数据';
  }
}

/* ------------------------------------------------------------------ 主循环 */

async function poll() {
  try {
    const r = await authFetch('/api/state', { cache: 'no-store' });
    if (r.status === 401) {
      if (!NEEDS_SETUP) showLoginGate('会话已过期，请重新登录');
      return;
    }
    if (!r.ok) throw new Error('HTTP ' + r.status);
    // 本机免凭据，轮询会成功 —— 但首次设置层不能被它顺手关掉，二者是竞态
    if (!SETUP) hideGate();
    render(await r.json());
  } catch (e) {
    setOfflineView();
  }
}

/* ------------------------------------------------------------------ 登录 / 初始化 */

let NEEDS_SETUP = false;
/* 节点账号是否已创建。后端 /api/setup/status 的 account 是 public() 对象
   （含 exists），登录响应同理；也接受布尔值。null = 未知（状态没取到）。
   1.1 升级后的实例没有账号：此时只有管理员口令能登录，门禁文案要如实说明。 */
let HAS_ACCOUNT = null;

function accountFlag(v) {
  if (typeof v === 'boolean') return v;
  if (v && typeof v === 'object') return !!v.exists;
  return null;
}

function gateError(msg) {
  const el = $('#gate-err');
  if (el) el.textContent = msg || '';
}

function showSetupGate() {
  NEEDS_SETUP = true;
  setSetup(true);
  $('#gate-title').textContent = '首次初始化';
  $('#gate-desc').textContent = '创建节点账号：用户名与口令都至少 8 位。';
  $('#gate-user').value = '';
  $('#gate-user').placeholder = '用户名（至少 8 位，不含空白）';
  $('#gate-pass').value = '';
  $('#gate-pass').placeholder = '口令（至少 8 位）';
  $('#gate-pass2').value = '';
  $('#gate-pass2-field').classList.remove('hidden');
  $('#gate-go').textContent = '初始化';
  $('#gate-later').classList.add('hidden');
  $('#gate-hint').textContent = '口令只以 scrypt 派生值落盘；用户名派生只读密钥，初始化后自动登录。';
  showGate();
}

function showLoginGate(msg) {
  NEEDS_SETUP = false;
  setSetup(false);
  $('#gate-title').textContent = '需要登录';
  if (HAS_ACCOUNT === false) {
    $('#gate-desc').textContent = '还没有节点账号：先用管理员口令登录，再在设置页「账号与节点」创建账号。';
    $('#gate-user').placeholder = '用户名（未创建账号时留空）';
    $('#gate-hint').textContent = '创建账号后可用「用户名」只读进入；口令始终是完整控制凭据。';
  } else {
    $('#gate-desc').textContent = '输入用户名与口令；只填用户名、口令留空可只读进入。';
    $('#gate-user').placeholder = '用户名（口令留空=只读进入）';
    $('#gate-hint').textContent = '只读会话下写操作禁用；完整控制需要用户名 + 口令。';
  }
  $('#gate-pass2-field').classList.add('hidden');
  $('#gate-pass2').value = '';
  $('#gate-pass').placeholder = '口令（留空=只读进入）';
  $('#gate-go').textContent = '登录';
  $('#gate-later').classList.add('hidden');
  gateMsg(msg || '');
  showGate();
  syncGateButton();
}

/* 登录态按钮文案：口令为空且填了用户名时是「只读进入」，否则「登录」。 */
function syncGateButton() {
  const go = $('#gate-go');
  if (!go || NEEDS_SETUP) return;
  const user = ($('#gate-user').value || '').trim();
  const pass = $('#gate-pass').value || '';
  go.textContent = (HAS_ACCOUNT !== false && !pass && user) ? '只读进入' : '登录';
}

async function submitGate() {
  const user = ($('#gate-user').value || '').trim();
  const pass = $('#gate-pass').value || '';
  gateError('');
  if (NEEDS_SETUP) {
    if (user.length < 8) return gateError('用户名至少 8 位');
    if (/\s/.test(user)) return gateError('用户名不能含空白字符');
    if (pass.length < 8) return gateError('口令至少 8 位');
    if (pass !== ($('#gate-pass2').value || '')) return gateError('两次输入的口令不一致');
    const r = await completeSetup(user, pass);
    if (!r.ok) return gateError(r.error);
    NEEDS_SETUP = false;
    HAS_ACCOUNT = true;
    setSetup(false);
    hideGate();
    poll();
    return;
  }
  if (!user && !pass) return gateError('请输入用户名；口令留空则只读进入');
  if (HAS_ACCOUNT === false && user && !pass) {
    return gateError('还没有节点账号：先用管理员口令登录，再在设置页创建账号');
  }
  const r = await apiLogin(user, pass);
  if (!r.ok) return gateError(r.error);
  if (r.session) {
    const flag = accountFlag(r.session.account);
    if (flag !== null) HAS_ACCOUNT = flag;
  }
  $('#gate-pass').value = '';
  hideGate();
  if (r.session && r.session.scope === 'read') toast('已进入只读会话', 'ok');
  poll();
}

async function initAuth() {
  try {
    const boot = await bootstrap();
    const flag = accountFlag(boot && boot.status ? boot.status.account : null);
    if (flag !== null) HAS_ACCOUNT = flag;
    if (boot.needsSetup) { showSetupGate(boot.launch); return; }
    if (boot.session) { hideGate(); poll(); return; }
    showLoginGate('登录后即可查看面板');
  } catch (e) {
    showLoginGate('无法连接后端：' + e);
  }
}

/* ------------------------------------------------------------------ 事件 */

function onTierToggle(el) {
  const group = el.closest('.tier-group');
  const body = group && group.querySelector('.tier-body');
  if (!body) return;
  const next = !body.hidden;
  body.hidden = next;
  el.setAttribute('aria-expanded', next ? 'false' : 'true');
  const caret = el.querySelector('.tier-caret');
  if (caret) caret.textContent = next ? '▸' : '▾';
  storeCollapse(el.dataset.machine, el.dataset.tier, next);
}

function repaintCards() {
  renderBoard(DATA);
  renderPinned(DATA);
}

function bindEvents() {
  document.addEventListener('click', (e) => {
    const tierBtn = e.target.closest('[data-toggle-tier]');
    if (tierBtn) return onTierToggle(tierBtn);

    const pinBtn = e.target.closest('[data-pin]');
    if (pinBtn) {
      togglePin(...(function () {
        const key = pinBtn.dataset.pin;
        const i = key.indexOf(':');
        return [key.slice(0, i), key.slice(i + 1)];
      })());
      repaintCards();
      if (settingsOpen()) renderSettingsPage();
      return;
    }

    const card = e.target.closest('#board .svc, #board .tile, #pinned .svc, #pinned .tile');
    if (card && !e.target.closest('button, input, select, label, a')) {
      return sideOpen(card.dataset.sid, card.dataset.snode);
    }

    const sideBtn = e.target.closest('[data-side]');
    if (sideBtn) return sideOpen(sideBtn.dataset.side, sideBtn.dataset.node);
    const saveP = e.target.closest('[data-save-params]');
    if (saveP) return saveParams(saveP);
    const urlBtn = e.target.closest('[data-url]');
    if (urlBtn) return openExternal(urlBtn.dataset.url);
    if (e.target.closest('#side-close')) return sideClose();

    const opBtn = e.target.closest('[data-op]');
    if (opBtn) {
      let args = null;
      if (opBtn.dataset.args) {
        try { args = JSON.parse(opBtn.dataset.args); } catch (err) { args = null; }
      }
      if (opBtn.dataset.runcell) return runOp(opBtn.dataset.op, opBtn, args);
      if (opBtn.dataset.action) return runOp(opBtn.dataset.op, opBtn, args);
      if (opBtn.dataset.lazy) {
        const box = opBtn.closest('[data-pane]');
        const it = currentItem();
        const op = it && (it.ops || []).find((x) => x.id === opBtn.dataset.op);
        if (box && op) {
          box.innerHTML = `<h3 class="sec">${esc(op.label || op.id)}</h3>`
            + '<div class="pane-body"><div class="empty">载入中…</div></div>';
          loadPane(box, op);
        }
        return;
      }
      return;
    }
    const openBtn = e.target.closest('[data-open]');
    if (openBtn) return openExternal(openBtn.dataset.open);
    const lpBtn = e.target.closest('[data-launch]');
    if (lpBtn) return doLaunch(lpBtn.dataset.launch, lpBtn.dataset.name, lpBtn);
    const stopBtn = e.target.closest('[data-stop]');
    if (stopBtn) return doStop(stopBtn.dataset.stop, stopBtn.dataset.name, stopBtn);
    const rsBtn = e.target.closest('[data-restart]');
    if (rsBtn) return doRestart(rsBtn.dataset.restart, rsBtn.dataset.name, rsBtn);

    if (e.target.closest('#open-settings')) return openSettings();
    if (e.target.closest('#settings-close')) return closeSettings();
    if (e.target.id === 'settings') return closeSettings();
    const un = e.target.closest('[data-unpin]');
    if (un) { unpin(un.dataset.unpin); renderPinned(DATA); renderBoard(DATA); renderSettingsPage(); return; }
    if (e.target.closest('[data-card-reset-global]')) {
      resetGlobalCardPrefs();
      repaintCards();
      renderSettingsPage();
      return;
    }
    if (e.target.closest('[data-card-reset]')) {
      if (SEL) {
        resetServiceCardPref(SEL.node, SEL.svc);
        renderSide();
        repaintCards();
      }
      return;
    }

    const saveSet = e.target.closest('[data-save-panel]');
    if (saveSet) {
      const section = saveSet.dataset.savePanel;
      const values = {};
      if (section === 'intervals') {
        document.querySelectorAll('[data-interval]').forEach((el) => {
          values[el.dataset.interval] = Number(el.value);
        });
      } else if (section === 'keepalive') {
        document.querySelectorAll('[data-ka]').forEach((el) => {
          if (el.dataset.ka === 'backoff') {
            values.backoff = el.value.split(',').map((x) => Number(x.trim())).filter((x) => x > 0);
          } else {
            values[el.dataset.ka] = Number(el.value);
          }
        });
      }
      savePanel(section, values).then((ok) => { if (ok) poll(); });
      return;
    }

    const saveCmd = e.target.closest('[data-save-commands]');
    if (saveCmd) {
      const box = saveCmd.closest('.cmd-edit');
      const sid = saveCmd.dataset.saveCommands;
      try {
        const restart = JSON.parse((box.querySelector('[data-cmd="restart"]') || {}).value || 'null');
        const stop = JSON.parse((box.querySelector('[data-cmd="stop"]') || {}).value || 'null');
        savePanel('commands', { id: sid, restart, stop }).then((ok) => { if (ok) poll(); });
      } catch (err) {
        toast(`命令不是合法 JSON：${err}`, 'bad');
      }
    }
  });

  document.addEventListener('change', (e) => {
    const cf = e.target.closest('[data-card-field]');
    if (cf && SEL) {
      setServiceCardPref(SEL.node, SEL.svc, cf.dataset.cardField, cf.checked);
      repaintCards();
      renderSide();
      return;
    }
    const pc = e.target.closest('[data-pref-card]');
    if (pc) {
      setGlobalCardPref(pc.dataset.prefCard, pc.checked);
      repaintCards();
      return;
    }
    if (e.target.closest('[data-pref-mobile]')) {
      setMobileHideOptional(e.target.checked);
      renderBoard(DATA);
      return;
    }
    const tierSel = e.target.closest('[data-service-tier]');
    if (tierSel) {
      savePanel('service', { id: tierSel.dataset.serviceTier, patch: { tier: tierSel.value } })
        .then((ok) => { if (ok) poll(); });
      return;
    }
    const kaBox = e.target.closest('[data-service-keepalive]');
    if (kaBox) {
      savePanel('service', { id: kaBox.dataset.serviceKeepalive, patch: { keepalive: kaBox.checked } })
        .then((ok) => { if (ok) poll(); });
    }
  });

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      const card = e.target.closest('#board .svc, #board .tile, #pinned .svc, #pinned .tile');
      if (card && card === e.target) {
        e.preventDefault();
        sideOpen(card.dataset.sid, card.dataset.snode);
      }
      return;
    }
    if (e.key !== 'Escape') return;
    if (confirmOpen()) { settleConfirm(false); return; }
    if (fileshareOpen()) { closeFileshare(); return; }
    if (settingsOpen()) { closeSettings(); return; }
    if (SEL) sideClose();
  });

  $('#refresh')?.addEventListener('click', poll);
  $('#side-close')?.addEventListener('click', sideClose);
  $('#brand')?.addEventListener('dblclick', jumpToAnomaly);

  const form = $('#gate-form');
  if (form) {
    form.addEventListener('submit', (e) => {
      e.preventDefault();
      submitGate();
    });
    form.addEventListener('input', syncGateButton);
    const later = $('#gate-later');
    if (later) later.addEventListener('click', () => { setSetup(false); hideGate(); });
  }

  // 跨过窄屏断点时状态行的取舍会变，立即重绘一次，不必等下一轮 3 秒
  if (NARROW) {
    const onNarrowChange = () => { if (DATA) renderBoard(DATA); };
    if (NARROW.addEventListener) NARROW.addEventListener('change', onNarrowChange);
    else if (NARROW.addListener) NARROW.addListener(onNarrowChange);
  }
}

/* 设置页被偏好变更触发重绘。 */
function renderSettingsPage() { renderSettings(); }

/* 节点/账号写操作成功后：先拉一轮状态，再把设置页按新快照重绘（否则要等 3 秒轮询）。 */
async function refreshAfterMesh() {
  await poll();
  if (settingsOpen()) renderSettingsPage();
}

bindConfirm();
bindEvents();
bindMeshEvents(refreshAfterMesh);
bindAddDevice(refreshAfterMesh);
bindFileshare();
document.addEventListener('mozu:open-account', () => {
  openSettings();
  renderSettingsPage();
});
setInterval(tickCountdowns, 1000);
initAuth();
setInterval(poll, POLL_MS);
