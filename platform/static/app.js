/* AutoShizuku 平台前端逻辑 */
"use strict";

// ---------------------------------------------------------------- 基础

const $ = (sel, root) => (root || document).querySelector(sel);
const $$ = (sel, root) => Array.from((root || document).querySelectorAll(sel));

let ME = null;

function toast(msg, err) {
  const t = $("#toast");
  t.textContent = msg;
  t.classList.toggle("err", !!err);
  t.classList.remove("hidden", "toast-out");
  void t.offsetWidth;                       // 重启动画
  clearTimeout(t._tm);
  t._tm = setTimeout(() => {
    t.classList.add("toast-out");
    t._tm2 = setTimeout(() => t.classList.add("hidden"), 180);
  }, 2600);
}

async function api(path, opts = {}) {
  const conf = { headers: {}, credentials: "same-origin", ...opts };
  if (conf.body && typeof conf.body === "object") {
    conf.headers["Content-Type"] = "application/json";
    conf.body = JSON.stringify(conf.body);
  }
  const resp = await fetch(path, conf);
  let data = {};
  try { data = await resp.json(); } catch (e) { /* empty */ }
  if (resp.status === 401 && !path.startsWith("/api/login") && !path.startsWith("/api/me")) {
    location.hash = "#/login";
    throw new Error(data.error || "未登录");
  }
  if (!resp.ok || data.ok === false) {
    throw new Error(data.error || `请求失败 (${resp.status})`);
  }
  return data;
}

function esc(s) {
  return String(s ?? "").replace(/[&<>"']/g,
    c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}

function fmtTs(ts) {
  if (!ts) return "—";
  const d = new Date(ts * 1000);
  const p = n => String(n).padStart(2, "0");
  return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

function soon(name) {
  toast(`「${name}」即将上线，敬请期待`);
}

// ---------------------------------------------------------------- 登录

let loginMode = "login";

function renderLogin() {
  $("#app-root").classList.add("hidden");
  const root = $("#login-root");
  root.classList.remove("hidden");
  const isReg = loginMode === "register";
  root.innerHTML = `
    <div class="login-card">
      <div class="login-logo">A</div>
      <h1>${isReg ? "创建账号" : "登录平台"}</h1>
      <div class="sub">手机自动化平台 · 重服务端 · 设备经云端中继接入</div>
      <div class="login-err hidden" id="login-err"></div>
      <div class="field"><label>用户名</label>
        <input id="f-username" placeholder="2-32 位，字母 / 数字 / _ - @" autocomplete="username"></div>
      <div class="field"><label>密码</label>
        <input id="f-password" type="password" placeholder="至少 6 位" autocomplete="current-password"></div>
      <button class="btn-primary" id="btn-submit">${isReg ? "注 册" : "登 录"}</button>
      <div class="login-switch">${
        isReg ? "已有账号？<a id='sw'>去登录</a>" : "还没有账号？<a id='sw'>注册一个</a>"
      }</div>
    </div>`;
  $("#sw").onclick = () => { loginMode = isReg ? "login" : "register"; renderLogin(); };
  const submit = async () => {
    const errEl = $("#login-err");
    errEl.classList.add("hidden");
    const btn = $("#btn-submit");
    btn.disabled = true;
    try {
      const data = await api(isReg ? "/api/register" : "/api/login", {
        method: "POST",
        body: { username: $("#f-username").value, password: $("#f-password").value },
      });
      ME = { username: data.username };
      enterApp();
      location.hash = "#/workbench";
      toast(data.message || "成功");
    } catch (e) {
      errEl.textContent = e.message;
      errEl.classList.remove("hidden");
    } finally {
      btn.disabled = false;
    }
  };
  $("#btn-submit").onclick = submit;
  root.querySelectorAll("input").forEach(i => i.addEventListener("keydown", e => {
    if (e.key === "Enter") submit();
  }));
}

// ---------------------------------------------------------------- 框架

const PAGE_NAMES = { workbench: "用户工作台", devices: "设备管理", market: "脚本市场", tasks: "工作台 · 定时任务", flows: "工作台 · 流程编排", points: "工作台 · 取点工具", history: "执行记录", settings: "平台设置" };
// 工作台的页签路由（不再单独占侧边栏；导航高亮统一落在「工作台」上）
const WB_TAB_ROUTES = ["flows", "points", "tasks"];

function enterApp() {
  $("#login-root").classList.add("hidden");
  $("#app-root").classList.remove("hidden");
  $("#uname").textContent = ME.username;
  $("#avatar").textContent = (ME.username || "A")[0].toUpperCase();
}

function route() {
  const hash = location.hash || "#/workbench";
  const name = hash.replace("#/", "") || "workbench";
  if (!ME) return;
  const view = $("#view");
  stopMonitor();
  if (name === "login" || !["workbench", "devices", "market", "tasks", "flows", "points", "history", "settings"].includes(name)) {
    location.hash = "#/workbench";
    return;
  }
  $$(".nav-item").forEach(el => {
    const r = el.dataset.route;
    el.classList.toggle("active", r === name || (r === "workbench" && WB_TAB_ROUTES.includes(name)));
  });
  $("#crumb-page").textContent = PAGE_NAMES[name] || name;
  if (name === "workbench") renderWorkbench(view);
  else if (name === "devices") renderDevices(view);
  else if (name === "tasks") renderTasks(wbShell(view, "tasks"));
  else if (name === "flows") renderFlows(wbShell(view, "flows"));
  else if (name === "points") renderPoints(wbShell(view, "points"));
  else if (name === "market") renderMarket(view);
  else if (name === "history") renderHistory(view);
  else if (name === "settings") renderSettings(view);
}

// ---------------------------------------------------------------- 工作台页签外壳

const WB_TABS = [
  { key: "live", id: "tab-live", route: "workbench", t: "实时监控", d: "远程连接 · 实时操作" },
  { key: "flows", id: "tab-flows", route: "flows", t: "流程编排", d: "画布编排 · 工具库" },
  { key: "points", id: "tab-points", route: "points", t: "取点工具", d: "截图取点 · 点位区域库" },
  { key: "tasks", id: "tab-tasks", route: "tasks", t: "定时任务", d: "定时执行 · 运行历史" },
];

/** 工作台页签 HTML（active = workbench / flows / points / tasks） */
function wbTabsHtml(active) {
  return `<div class="wb-tabs">${WB_TABS.map(x => `
      <div class="wb-tab${x.key === active ? " active" : ""}" id="${x.id}" data-route="${x.route}">
        <div class="t">${x.t}</div><div class="d">${x.d}</div>
      </div>`).join("")}
    </div>`;
}

function wireWbTabs(root) {
  $$(".wb-tab", root || document).forEach(el => {
    el.onclick = () => {
      const r = el.dataset.route;
      if (r && location.hash !== "#/" + r) location.hash = "#/" + r;
    };
  });
}

/** 工作台子页外壳：顶部固定渲染工作台页签，返回 #wb-sub 容器供子页填充内容 */
function wbShell(view, active) {
  view.innerHTML = wbTabsHtml(active) + `<div id="wb-sub"></div>`;
  wireWbTabs(view);
  const sub = $("#wb-sub", view);
  return sub;
}

// ---------------------------------------------------------------- 设备管理

function devLabel(d) {
  return `${d.name || d.deviceId}${d.shared ? "（共享）" : ""}${d.online ? "" : "（离线）"}`;
}

async function renderDevices(view) {
  view.innerHTML = `<div class="page-title">设备管理</div>
    <div class="page-sub">绑定自己的设备，或输入好友分享的控制码直接操控对方账号下的手机（实时监控、操控、录制、流程、定时任务都可用）</div>
    <div class="panel"><h3>已绑定设备</h3><div id="dev-list"><div class="empty-tip">加载中…</div></div></div>
    <div class="panel"><h3>用控制码添加设备</h3>
      <div class="form-grid">
        <div class="field"><label>控制码（对方在「设备管理 → 控制码」生成，例如 ABCD-EFGH）</label>
          <input id="cc-input" maxlength="12" placeholder="输入 8 位控制码" autocomplete="off" spellcheck="false"></div>
        <div class="full"><button class="btn orange" id="cc-add">添加设备</button>
          <span class="tpl-meta" style="margin-left:10px">添加后对方手机出现在上方列表</span></div>
      </div>
    </div>
    <div class="panel"><h3>绑定新设备</h3>
      <div class="form-grid">
        <div class="field"><label>中继设备（手机需开启云端中继）</label>
          <select id="b-relay"><option>加载中…</option></select></div>
        <div class="field"><label>备注名称（可选）</label>
          <input id="b-name" placeholder="例如：Redmi 主力机"></div>
        <div class="field full"><label>该设备的 MCP 令牌（App「MCP」页客户端配置里查看）</label>
          <input id="b-token" placeholder="例如 9cb33c…"></div>
        <div class="full"><button class="btn orange" id="b-bind">验证并绑定</button></div>
      </div>
    </div>`;
  const load = async () => {
    const list = $("#dev-list");
    try {
      const [mine, relay] = await Promise.all([
        api("/api/devices"),
        api("/api/relay/devices").catch(() => ({ devices: [], relay: false })),
      ]);
      const onlineMap = {};
      (relay.devices || []).forEach(d => onlineMap[d.id] = d.online);
      if (!mine.devices.length) {
        list.innerHTML = `<div class="empty-tip">还没有设备：下面可绑定自己的设备，或用好友的控制码添加对方的手机</div>`;
      } else {
        list.innerHTML = `<table class="list"><thead><tr>
            <th>名称</th><th>设备 ID</th><th>状态</th><th>来源</th><th>操作</th></tr></thead><tbody>${
          mine.devices.map(d => `<tr>
            <td><b>${esc(d.name || d.deviceId)}</b></td><td>${esc(d.deviceId)}</td>
            <td><span class="dot ${d.online ? "on" : "off"}"></span>${d.online ? "在线" : "离线"}</td>
            <td>${d.shared
              ? `<span class="badge ok">共享自 ${esc(d.owner || "好友")}</span>`
              : `<span class="badge gray">我的设备</span>${d.controlCode ? ` <span class="badge ok">控制码已开启</span>` : ""}`}</td>
            <td>${d.shared
              ? `<button class="btn small" data-info="${d.id}">设备信息</button>
                 <button class="btn small danger" data-unshare="${d.id}" data-name="${esc(d.name || d.deviceId)}">移除</button>`
              : `<button class="btn small" data-info="${d.id}">设备信息</button>
                 <button class="btn small" data-cc="${d.id}" data-ccname="${esc(d.name || d.deviceId)}">控制码</button>
                 <button class="btn small danger" data-un="${d.id}">解绑</button>`}</td>
          </tr>`).join("")}</tbody></table>`;
        $$("button[data-un]", list).forEach(b => b.onclick = async () => {
          if (!(await uiConfirm("确定解绑该设备？解绑后控制码与共享好友也会一并失效。"))) return;
          await api(`/api/devices/${b.dataset.un}`, { method: "DELETE" });
          toast("已解绑"); load();
        });
        $$("button[data-unshare]", list).forEach(b => b.onclick = async () => {
          if (!(await uiConfirm(`移除共享设备「${b.dataset.name}」？移除后你将无法再操控这台手机。`))) return;
          try {
            const r = await api(`/api/devices/${b.dataset.unshare}`, { method: "DELETE" });
            toast(r.message || "已移除");
            load();
          } catch (e) { toast(e.message, true); }
        });
        $$("button[data-cc]", list).forEach(b => b.onclick = () =>
          openControlCodeModal(+b.dataset.cc, b.dataset.ccname, load));
        $$("button[data-info]", list).forEach(b => b.onclick = async () => {
          try {
            const r = await api(`/api/devices/${b.dataset.info}/info`);
            showModal("设备信息", `<pre style="white-space:pre-wrap;font-size:12px;color:#555">${esc(r.info)}</pre>`);
          } catch (e) { toast(e.message, true); }
        });
      }
      // 绑定下拉
      const sel = $("#b-relay");
      const rdevs = relay.devices || [];
      if (!rdevs.length) {
        sel.innerHTML = `<option value="">（中继无设备 / 中继不可达）</option>`;
      } else {
        sel.innerHTML = rdevs.map(d =>
          `<option value="${esc(d.id)}">${esc(d.id)} · ${d.online ? "在线" : "离线"}</option>`).join("");
      }
    } catch (e) {
      list.innerHTML = `<div class="empty-tip">${esc(e.message)}</div>`;
    }
  };
  $("#cc-add").onclick = async () => {
    const input = $("#cc-input");
    const code = input.value.trim();
    if (!code) { toast("请输入控制码", true); input.focus(); return; }
    const btn = $("#cc-add");
    btn.disabled = true; btn.textContent = "验证中…";
    try {
      const r = await api("/api/control-codes/redeem", { method: "POST", body: { code } });
      toast(r.message || "已添加设备");
      input.value = "";
      await load();
    } catch (e) { toast(e.message, true); }
    finally { btn.disabled = false; btn.textContent = "添加设备"; }
  };
  $("#cc-input").onkeydown = e => { if (e.key === "Enter") $("#cc-add").click(); };
  $("#b-bind").onclick = async () => {
    try {
      const r = await api("/api/devices", {
        method: "POST",
        body: { deviceId: $("#b-relay").value, token: $("#b-token").value.trim(), name: $("#b-name").value.trim() },
      });
      toast(r.message || "绑定成功");
      $("#b-token").value = ""; $("#b-name").value = "";
      load();
    } catch (e) { toast(e.message, true); }
  };
  await load();
}

async function copyText(text) {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    await navigator.clipboard.writeText(text);
    return;
  }
  const ta = document.createElement("textarea");
  ta.value = text;
  ta.style.position = "fixed"; ta.style.left = "-9999px";
  document.body.appendChild(ta);
  ta.select();
  const ok = document.execCommand("copy");
  ta.remove();
  if (!ok) throw new Error("copy failed");
}

async function openControlCodeModal(rowId, name, onChanged) {
  let st;
  try { st = await api(`/api/devices/${rowId}/control-code`); }
  catch (e) { toast(e.message, true); return; }
  const code = st.code || "";
  const shares = st.shares || [];
  showModal(`控制码 · ${name || ""}`, `
    <div class="mk-pub-tip">把控制码发给好友，好友登录自己的账号后，在「设备管理 → 用控制码添加设备」输入即可操控这台手机（实时监控、点击滑动、录制、流程、定时任务）。控制码等同于这台手机的控制权限，请只发给信任的人；重置后旧码立即失效，已添加的好友仍可继续使用，可在下方单独移除。</div>
    ${code ? `
      <div class="cc-code-box">
        <div class="cc-code" id="cc-code-text">${esc(code)}</div>
        <button class="btn tiny" id="cc-copy">复制</button>
      </div>
      <div class="cc-row-actions">
        <button class="btn small" id="cc-reset">重置控制码</button>
        <button class="btn small danger" id="cc-off">关闭控制码并移除好友</button>
      </div>` : `
      <div class="cc-empty">还没有开启控制码。生成后把 8 位控制码发给好友，对方输入后就能在对方的「设备管理」里看到并操控这台手机。</div>
      <div class="cc-row-actions"><button class="btn small orange" id="cc-gen">生成控制码</button></div>`}
    <div class="cc-shares-title">已通过控制码添加的好友（${shares.length}）</div>
    <div class="cc-shares">${shares.length ? shares.map(sh => `
      <div class="cc-share">
        <div class="cc-share-info"><b>${esc(sh.username)}</b><span class="tpl-meta">${fmtTs(sh.createdAt)} 添加</span></div>
        <button class="btn tiny danger" data-cc-rm="${sh.userId}" data-cc-name="${esc(sh.username)}">移除</button>
      </div>`).join("") : `<div class="empty-tip cc-empty-tip">还没有好友用控制码添加这台设备</div>`}</div>`);
  const changed = () => { if (typeof onChanged === "function") onChanged(); };
  if ($("#cc-gen")) $("#cc-gen").onclick = async () => {
    const b = $("#cc-gen"); b.disabled = true; b.textContent = "生成中…";
    try {
      const r = await api(`/api/devices/${rowId}/control-code`, { method: "POST" });
      toast(r.message || "控制码已生成");
      changed();
      openControlCodeModal(rowId, name, onChanged);
    } catch (e) { toast(e.message, true); b.disabled = false; b.textContent = "生成控制码"; }
  };
  if ($("#cc-reset")) $("#cc-reset").onclick = async () => {
    if (!(await uiConfirm("重置后旧控制码立即失效，需要把新码重新发给好友；已添加的好友不受影响。确定重置？"))) return;
    try {
      const r = await api(`/api/devices/${rowId}/control-code`, { method: "POST" });
      toast(r.message || "控制码已重置");
      openControlCodeModal(rowId, name, onChanged);
    } catch (e) { toast(e.message, true); }
  };
  if ($("#cc-off")) $("#cc-off").onclick = async () => {
    if (!(await uiConfirm("关闭控制码后旧码立即失效，并移除所有已添加的好友（他们马上失去这台手机的控制权）。确定关闭？"))) return;
    try {
      await api(`/api/devices/${rowId}/control-code`, { method: "DELETE" });
      toast("已关闭控制码并移除共享好友");
      changed();
      openControlCodeModal(rowId, name, onChanged);
    } catch (e) { toast(e.message, true); }
  };
  if ($("#cc-copy")) $("#cc-copy").onclick = async () => {
    try { await copyText(code); toast("控制码已复制"); }
    catch (e) { toast("复制失败，请手动选中控制码复制", true); }
  };
  $$("[data-cc-rm]", $("#modal-box")).forEach(b => b.onclick = async () => {
    if (!(await uiConfirm(`移除好友「${b.dataset.ccName}」对这台设备的控制权限？`))) return;
    try {
      await api(`/api/devices/${rowId}/shares/${b.dataset.ccRm}`, { method: "DELETE" });
      toast("已移除该好友的控制权限");
      openControlCodeModal(rowId, name, onChanged);
    } catch (e) { toast(e.message, true); }
  });
}

// ---------------------------------------------------------------- 工作台 / 实时监控

const MON = { mode: "idle", device: null, ws: null, decoder: null, frames: 0,
  vmeta: null, timer: null, stats: null, busy: false, probe: 0, lastSig: "", fps: 60,
  zoom: 1, pan: { x: 0, y: 0 }, panning: null, lastDraw: 0 };

// 网页录制：录制开启时，监控画面上的每次点击/滑动/长按/按键都记为步骤（移植自 clashofclans 监控录制）
const REC = { on: false, steps: [], startAt: 0, lastAt: 0, screen: null, dev: null };

/** 记录一步（间隔 >= 600ms 自动插入 wait，单段最长 5s 防回放傻等） */
function recStep(step) {
  if (!REC.on) return;
  const now = Date.now();
  if (REC.lastAt && now - REC.lastAt >= 600) {
    REC.steps.push({ type: "wait", ms: Math.min(now - REC.lastAt, 5000) });
  }
  REC.lastAt = now;
  REC.steps.push(step);
  const btn = $("#btn-rec");
  if (btn) btn.textContent = `■ 录制中（${REC.steps.length} 步）`;
}

function stopMonitor() {
  clearInterval(MON.timer); MON.timer = null;
  clearInterval(MON.stats); MON.stats = null;
  MON.busy = false;
  if (REC.on) stopRecording(false);
  if (MON.ws) { try { MON.ws.onclose = null; MON.ws.onerror = null; MON.ws.close(); } catch (e) { /* ignore */ } MON.ws = null; }
  if (MON.decoder) { try { MON.decoder.close(); } catch (e) { /* ignore */ } MON.decoder = null; }
  const v = $("#mirror-video");
  if (v && v.src) {
    try { v.pause(); } catch (e) { /* ignore */ }
    v.removeAttribute("src");
    try { v.load(); } catch (e) { /* ignore */ }
    v.style.display = "none";
  }
    MON.mseSb = null; MON.mseMs = null; MON.mseReady = false;
    MON.remux = null; MON.msePend = []; MON.engine = null;
    MON.device = null;
    MON.mode = "idle";
    MON.vmeta = null;
    const mw = $("#mirror");
    if (mw) { mw.classList.remove("live"); const mv = $("#mirror-video"); if (mv) mv.style.aspectRatio = ""; }
    MON.zoom = 1; MON.pan = { x: 0, y: 0 }; MON.panning = null;
    ["#mirror-img", "#mirror-video", "#mirror-canvas"].forEach(s => { const el = $(s); if (el) { el.style.transform = ""; el.style.willChange = ""; } });
}

async function renderWorkbench(view) {
  let devices = [];
  try { devices = (await api("/api/devices")).devices; } catch (e) { /* ignore */ }
  window.__wbDevices = devices;
  const online = devices.filter(d => d.online);
  view.innerHTML = `
    ${wbTabsHtml("live")}
    <div class="wb-head">
      <div>
        <div class="page-title">实时监控</div>
        <div class="page-sub">远程连接手机，实时操作画面：你的指令会生效（点击画面 = 点击手机）</div>
      </div>
      <div class="wb-actions">
        <button class="btn orange" id="btn-mon">▶ 开始监控</button>
        <button class="btn" id="btn-rec">● 开始录制</button>
        <button class="btn" id="btn-rec-lib">录像库</button>
        <button class="btn" id="btn-shot">截一帧</button>
      </div>
    </div>
    <div class="ctrl-row">
      <span class="lbl">设备</span>
      <select id="w-dev">${devices.length ? devices.map(d =>
        `<option value="${d.id}" ${d.online ? "" : "disabled"}>${esc(devLabel(d))}</option>`
      ).join("") : "<option value=''>（尚未绑定设备）</option>"}</select>
      <button class="btn small" id="w-refresh">刷新</button>
      <span class="lbl">帧率</span>
      <span class="seg" id="w-fps">
        ${[10, 20, 30, 60].map(f => `<button data-f="${f}" class="${f === MON.fps ? "active" : ""}">${f}</button>`).join("")}
      </span>
      <span class="lbl">画质</span>
      <span class="seg" id="w-quality">
        <button data-q="40" class="active">流畅</button><button data-q="60">标准</button><button data-q="85">高清</button>
      </span>
      <span class="lbl">远程控制</span>
      <label class="switch"><input type="checkbox" id="w-ctrl" checked><span class="track"></span></label>
    </div>
    <div class="mirror-wrap" id="mirror">
      <div class="side-keys" id="side-keys" style="display:none">
        <button class="key-btn" data-key="back">返回</button>
        <button class="key-btn" data-key="home">主页</button>
        <button class="key-btn" data-key="recents">最近</button>
        <button class="key-btn" data-key="volume_up">音量+</button>
        <button class="key-btn" data-key="volume_down">音量-</button>
      </div>
      <div class="mirror-empty" id="mirror-empty">开始监控后，这里会显示手机实时画面<br>点击画面即可远程操作</div>
      <img id="mirror-img" style="display:none">
      <video id="mirror-video" style="display:none" muted playsinline></video>
      <canvas id="mirror-canvas" style="display:none"></canvas>
    </div>
    <div class="mirror-status">
      <span>状态 <b id="s-state">未连接</b></span>
      <span>延迟 <b id="s-latency">—</b></span>
      <span>分辨率 <b id="s-res">—</b></span>
      <span>帧 <b id="s-frames">0</b></span>
      <span id="s-extra"></span>
    </div>`;

  wireWbTabs(view);
  $$("#w-fps button").forEach(b => b.onclick = () => {
    MON.fps = +b.dataset.f;
    $$("#w-fps button").forEach(x => x.classList.toggle("active", x === b));
    // 视频模式下帧率上限实时生效（WebCodecs 渲染节流读 MON.fps），无需重连
    if (MON.device && MON.mode === "shot") { stopMonitor(); startMonitor(); }
  });
  let quality = 60;
  $$("#w-quality button").forEach(b => b.onclick = () => {
    quality = +b.dataset.q;
    $$("#w-quality button").forEach(x => x.classList.toggle("active", x === b));
  });
  $("#w-refresh").onclick = () => renderWorkbench(view);
  $("#btn-mon").onclick = () => {
    const devId = $("#w-dev").value;
    if (!devId) { toast("请先绑定设备", true); return; }
    if (MON.device) { stopMonitor(); setMonUi(false); } else { startMonitor(); setMonUi(true); }
  };
  $("#btn-shot").onclick = async () => {
    const devId = $("#w-dev").value;
    if (!devId) { toast("请先绑定设备", true); return; }
    if (MON.mode === "video") { toast("实时流已开启，画面即为实时帧"); return; }
    await grabFrame(devId, true);
  };
  $("#btn-rec").onclick = () => {
    const devId = $("#w-dev").value;
    if (!REC.on) {
      if (!devId) { toast("请先绑定设备", true); return; }
      if (MON.mode === "idle") { toast("请先开始监控：录制记录的是监控画面上的操作", true); return; }
      REC.on = true; REC.steps = []; REC.startAt = Date.now(); REC.lastAt = 0;
      REC.dev = devId;
      REC.screen = MON.vmeta ? MON.vmeta.screen : null;
      $("#btn-rec").textContent = "■ 录制中（0 步）";
      $("#btn-rec").classList.add("orange");
      toast("开始录制：画面上的每次点击/滑动/长按/按键都会被记录");
    } else {
      stopRecording(true);
    }
  };
  $("#btn-rec-lib").onclick = () => openRecPanel();
  $$("#side-keys .key-btn").forEach(b => b.onclick = () => sendKey($("#w-dev").value, b.dataset.key));

  const img = $("#mirror-img");
  const video = $("#mirror-video");
  const canvas = $("#mirror-canvas");
  const ctx2d = canvas.getContext("2d");
  const wrap = $("#mirror");

  // 十字准星 + 实时坐标跟随（映射为手机屏幕物理坐标）
  const coord = document.createElement("div");
  coord.className = "coord-badge";
  wrap.appendChild(coord);

  // ---- 滚轮缩放 + 平移（仅视觉变换；坐标换算全部走 getBoundingClientRect，缩放后点击/滑动依然精准）----
  const zoomHint = document.createElement("div");
  zoomHint.className = "mirror-zoom-hint";
  wrap.appendChild(zoomHint);

  function applyMirrorTransform() {
    const t = MON.zoom > 1 ? `translate(${MON.pan.x}px, ${MON.pan.y}px) scale(${MON.zoom})` : "";
    [img, video, canvas].forEach(el => { el.style.transform = t; el.style.willChange = t ? "transform" : ""; });
    wrap.classList.toggle("zoomed", MON.zoom > 1);
    if (MON.zoom > 1) {
      zoomHint.style.display = "block";
      zoomHint.textContent = `${Math.round(MON.zoom * 100)}% · 滚轮缩放 · Shift+拖动/中键平移 · 双击复位`;
    } else zoomHint.style.display = "none";
  }
  function resetMirrorZoom() { MON.zoom = 1; MON.pan = { x: 0, y: 0 }; MON.panning = null; applyMirrorTransform(); }

  wrap.addEventListener("wheel", e => {
    if (MON.mode === "idle") return;
    e.preventDefault();
    const el = MON.mode === "video" ? (MON.engine === "mse" ? video : canvas) : img;
    const r = el.getBoundingClientRect();
    const old = MON.zoom;
    const next = Math.min(5, Math.max(1, old * (e.deltaY > 0 ? 0.88 : 1.14)));
    if (next === old) return;
    if (next > 1 && next > old) {
      // 以鼠标位置为锚点：平移增量 = 鼠标相对画面中心的偏移 × 缩放变化
      const cx = r.left + r.width / 2, cy = r.top + r.height / 2;
      MON.pan.x += (e.clientX - cx) * (1 - next / old);
      MON.pan.y += (e.clientY - cy) * (1 - next / old);
    }
    if (next <= 1.01) { MON.zoom = 1; MON.pan = { x: 0, y: 0 }; } else MON.zoom = next;
    applyMirrorTransform();
  }, { passive: false });
  wrap.addEventListener("dblclick", resetMirrorZoom);
  wrap.addEventListener("mousedown", e => { if (e.button === 1) e.preventDefault(); }); // 阻止中键自动滚动

  // 平移：放大后 Shift+左键拖动 / 中键拖动（不与远程点击/滑动冲突）
  wrap.addEventListener("pointerdown", e => {
    const onMedia = e.target === canvas || e.target === img || e.target === video;
    if (!onMedia || MON.zoom <= 1 || MON.panning) return;
    if (!(e.shiftKey && e.button === 0) && e.button !== 1) return;
    e.preventDefault();
    MON.panning = { x: e.clientX - MON.pan.x, y: e.clientY - MON.pan.y };
    try { wrap.setPointerCapture(e.pointerId); } catch (err) { /* ignore */ }
  });
  wrap.addEventListener("pointermove", e => {
    if (!MON.panning) return;
    const el = MON.mode === "video" ? (MON.engine === "mse" ? video : canvas) : img;
    const r = el.getBoundingClientRect();
    MON.pan.x = Math.max(-(r.width / 2), Math.min(r.width / 2, e.clientX - MON.panning.x));
    MON.pan.y = Math.max(-(r.height / 2), Math.min(r.height / 2, e.clientY - MON.panning.y));
    applyMirrorTransform();
  });
  wrap.addEventListener("pointerup", () => { MON.panning = null; });
  wrap.addEventListener("pointercancel", () => { MON.panning = null; });


  // 显示区域坐标 → 手机物理坐标（视频模式用画布/video，其他模式用 img）
  function pointToScreen(cx, cy) {
    if (MON.mode === "video" && MON.vmeta) {
      const m = MON.vmeta;
      const isMse = MON.engine === "mse";
      const el = isMse ? video : canvas;
      const natW = isMse ? el.videoWidth : el.width;
      const natH = isMse ? el.videoHeight : el.height;
      if (!natW || !natH) return null;
      const r = el.getBoundingClientRect();
      let px, py;
      if (isMse) {
        // video 元素宽高比=内容比 + object-fit:cover：方帧铺满、黑边被裁掉，按 cover 数学还原帧坐标
        // （cover 始终居中绘制，即使元素被 max-height 压扁，此映射对可见区域依然精确）
        const F = m.frame[0] || m.frame[1];
        const scale = Math.max(r.width / F, r.height / F);
        const drawW = F * scale, drawH = F * scale;
        const offX = r.left + (r.width - drawW) / 2, offY = r.top + (r.height - drawH) / 2;
        if (cx < offX || cx > offX + drawW || cy < offY || cy > offY + drawH) return null;
        px = (cx - offX) / scale - (m.frame[0] - m.content[0]) / 2;
        py = (cy - offY) / scale - (m.frame[1] - m.content[1]) / 2;
      } else {
        // WebCodecs canvas 只画内容区（无黑边）；元素可能被 max-width/max-height 约束产生留边
        // （object-fit:contain 居中），必须按 contain 数学映射，否则竖屏横向整体偏移
        const scale = Math.min(r.width / natW, r.height / natH);
        const drawW = natW * scale, drawH = natH * scale;
        const offX = r.left + (r.width - drawW) / 2, offY = r.top + (r.height - drawH) / 2;
        if (cx < offX || cx > offX + drawW || cy < offY || cy > offY + drawH) return null;
        px = (cx - offX) / scale;
        py = (cy - offY) / scale;
      }
      if (px < 0 || px >= m.content[0] || py < 0 || py >= m.content[1]) return null;
      return { x: Math.round(px / m.content[0] * m.screen[0]),
               y: Math.round(py / m.content[1] * m.screen[1]) };
    }
    return imgToScreen(cx, cy, img);
  }
  wrap.addEventListener("mousemove", e => {
    const p = pointToScreen(e.clientX, e.clientY);
    if (!p || MON.mode === "idle") { coord.style.display = "none"; return; }
    const wr = wrap.getBoundingClientRect();
    coord.style.display = "block";
    coord.style.left = Math.min(e.clientX - wr.left + 14, wr.width - 90) + "px";
    coord.style.top = Math.min(e.clientY - wr.top + 14, wr.height - 30) + "px";
    coord.textContent = `(${p.x}, ${p.y})`;
  });
  wrap.addEventListener("mouseleave", () => { coord.style.display = "none"; });

  // 点击 = tap；拖动 = swipe（仅画面区域响应，按键栏不触发；平移中不触发远程操作）
  let drag = null;
  wrap.addEventListener("pointerdown", e => {
    if (MON.panning) return;
    if (e.target !== canvas && e.target !== img && e.target !== video) return;
    if (!$("#w-ctrl").checked || !pointToScreen(e.clientX, e.clientY)) return;
    drag = { x: e.clientX, y: e.clientY, t: Date.now() };
  });
  wrap.addEventListener("pointerup", async e => {
    if (MON.panning) return;
    if (!drag) return;
    if (!$("#w-ctrl").checked) { drag = null; return; }
    const pressMs = Date.now() - drag.t;
    const p1 = pointToScreen(drag.x, drag.y);
    const p2 = pointToScreen(e.clientX, e.clientY);
    drag = null;
    if (!p1 || !p2) return;
    const devId = $("#w-dev").value;
    const dist = Math.hypot(p2.x - p1.x, p2.y - p1.y);
    try {
      if (dist < 15 && pressMs < 600) {
        await control(devId, "tap", { x: p1.x, y: p1.y });
        recStep({ type: "tap", x: p1.x, y: p1.y });
        toast(`已点击 (${p1.x}, ${p1.y})`);
      } else if (dist < 15) {
        await control(devId, "long_press", { x: p1.x, y: p1.y, duration: pressMs });
        recStep({ type: "long_press", x: p1.x, y: p1.y, duration: pressMs });
        toast(`已长按 (${p1.x}, ${p1.y}) ${pressMs}ms`);
      } else if (dist >= 15) {
        await control(devId, "swipe", { x1: p1.x, y1: p1.y, x2: p2.x, y2: p2.y, duration: 400 });
        recStep({ type: "swipe", x1: p1.x, y1: p1.y, x2: p2.x, y2: p2.y, duration: 400 });
        toast(`已滑动 (${p1.x},${p1.y}) → (${p2.x},${p2.y})`);
      }
    } catch (err) { toast(err.message, true); }
  });

  function setMonUi(on) {
    $("#btn-mon").textContent = on ? "■ 停止监控" : "▶ 开始监控";
    $("#s-state").textContent = on ? "连接中" : "未连接";
    $("#side-keys").style.display = on ? "flex" : "none";
  }
  function startMonitor() {
    const devId = $("#w-dev").value;
    if (!devId) return;
    stopMonitor();
    MON.device = devId;
    MON.frames = 0; MON.lastSig = ""; MON.probe = 0;
    MON.stats = setInterval(sampleStats, 1000);
    const engine = pickEngine();
    if (engine) {
      startVideo(devId, engine);
    } else {
      degrade(devId, "浏览器不支持 WebCodecs / MSE 硬解码（建议 Chrome / Edge 94+），使用截图模式");
    }
  }
  // 解码引擎选择：优先 WebCodecs（低延迟），回退 MSE（兼容性最广），都没有才降级截图
  function pickEngine() {
    if (window.VideoDecoder && window.EncodedVideoChunk) return "webcodecs";
    if (window.MediaSource && window.MediaSource.isTypeSupported &&
        MediaSource.isTypeSupported('video/mp4; codecs="avc1.42E01E"')) return "mse";
    return null;
  }
  // H.264 实时视频：WS 接入平台代理，WebCodecs 或 MSE 硬解码
  function startVideo(devId, engine) {
    MON.mode = "video";
    MON.engine = engine;
    const proto = location.protocol === "https:" ? "wss://" : "ws://";
    let ws;
    try { ws = new WebSocket(`${proto}${location.host}/api/devices/${devId}/video`); }
    catch (e) { degrade(devId, "实时流连接失败"); return; }
    ws.binaryType = "arraybuffer";
    MON.ws = ws;
    ws.onopen = () => vlog("ws open");
    $("#s-state").textContent = "H.264 连接中";
    $("#s-latency").textContent = "流式";
    let decoder = null;

    ws.onmessage = ev => {
      if (typeof ev.data === "string") {
        let msg = null;
        try { msg = JSON.parse(ev.data); } catch (e) { return; }
        if (msg.type === "video-meta") {
          MON.vmeta = msg;
          if (engine === "webcodecs") {
            canvas.width = msg.content[0];
            canvas.height = msg.content[1];
            canvas.style.display = "block";
            video.style.display = "none";
          } else {
            // 方帧内嵌内容条：元素宽高比设为内容比 + object-fit:cover → 黑边被裁掉，画面铺满
            video.style.aspectRatio = `${msg.content[0]} / ${msg.content[1]}`;
            video.style.display = "block";
            canvas.style.display = "none";
          }
          wrap.classList.add("live");
          img.style.display = "none";
          $("#mirror-empty").style.display = "none";
          $("#s-res").textContent = `${msg.screen[0]} × ${msg.screen[1]}`;
        } else if (msg.type === "error") {
          degrade(devId, msg.message || "实时流不可用");
        }
        return;
      }
      // H.264 包：[0x02][kind][pts 8B][len 4B][payload]
      const u8 = new Uint8Array(ev.data);
      if (u8.length < 14 || u8[0] !== 2) return;
      const dv = new DataView(ev.data);
      const kind = u8[1];
      const pts = Number(dv.getBigUint64(2));
      const len = dv.getUint32(10);
      const payload = u8.subarray(14, 14 + len);
      if (kind === 1) {
        // 配置帧（SPS+PPS）→ 组装解码器
        if (engine === "webcodecs") {
          try {
            const nals = splitNals(payload);
            const sps = nals.find(n => (n[0] & 0x1f) === 7);
            const pps = nals.find(n => (n[0] & 0x1f) === 8);
            if (!sps || !pps) throw new Error("缺少 SPS/PPS");
            const codec = "avc1." + [sps[1], sps[2], sps[3]]
              .map(b => b.toString(16).padStart(2, "0")).join("");
            decoder = new VideoDecoder({
              output: frame => {
                MON.frames++;
                // 帧率上限（60 = 不节流，画面全速渲染）：低档位省 CPU，选择即生效
                if (MON.fps >= 60) {
                  drawFrame(frame);
                } else {
                  const now = performance.now();
                  if (now - MON.lastDraw >= 900 / MON.fps) { MON.lastDraw = now; drawFrame(frame); }
                }
                frame.close();
              },
              error: err => degrade(devId, "解码失败：" + err.message)
            });
            decoder.configure({
              codec,
              description: buildAvcDescription(sps, pps),
              optimizeForLatency: true
            });
            MON.decoder = decoder;
            $("#s-extra").textContent = "";
          } catch (e) {
            degrade(devId, "WebCodecs 初始化失败：" + e.message);
          }
        } else {
          try {
            const nals = splitNals(payload);
            const sps = nals.find(n => (n[0] & 0x1f) === 7);
            const pps = nals.find(n => (n[0] & 0x1f) === 8);
            if (!sps || !pps) throw new Error("缺少 SPS/PPS");
            teardownMse();
            setupMse(devId, sps, pps)
              .then(() => { $("#s-extra").textContent = ""; })
              .catch(e => degrade(devId, "MSE 初始化失败：" + e.message));
          } catch (e) {
            degrade(devId, "MSE 初始化失败：" + e.message);
          }
        }
        return;
      }
      if (engine === "webcodecs") {
        if (!decoder || decoder.state !== "configured") return;
        try {
          decoder.decode(new EncodedVideoChunk({
            type: kind === 2 ? "key" : "delta",
            timestamp: pts,
            data: annexbToAvcc(payload)
          }));
        } catch (e) { /* 单包失败忽略，下个关键帧自动恢复 */ }
      } else if (MON.mseReady) {
        mseFrame(annexbToAvcc(payload), pts, kind === 2);
      }
    };
    ws.onerror = () => {
      vlog("ws error");
      if (MON.device === devId && MON.mode === "video") degrade(devId, "实时流连接失败");
    };
    ws.onclose = ev => {
      vlog("ws close code=" + ev.code + " clean=" + ev.wasClean);
      if (MON.device === devId && MON.mode === "video") {
        degrade(devId, "实时流已断开（手机端未开启或离线），5 秒内自动重试");
      }
    };
  }
  // 解码帧绘制：裁掉方形编码帧的黑边，只画内容区
  function drawFrame(frame) {
    const m = MON.vmeta;
    if (!m) return;
    ctx2d.drawImage(frame, (m.frame[0] - m.content[0]) / 2, (m.frame[1] - m.content[1]) / 2,
      m.content[0], m.content[1], 0, 0, canvas.width, canvas.height);
  }
  // 轻量诊断日志（环形，供远程排查：window.__vlog）
  window.__vlog = window.__vlog || [];
  function vlog() {
    const t = new Date().toTimeString().slice(0, 8);
    window.__vlog.push(t + " " + Array.prototype.join.call(arguments, " "));
    if (window.__vlog.length > 80) window.__vlog.shift();
  }
  function degrade(devId, hint) {
    vlog("degrade:", hint);
    if (MON.ws) { try { MON.ws.onclose = null; MON.ws.onerror = null; MON.ws.close(); } catch (e) { /* ignore */ } MON.ws = null; }
    if (MON.decoder) { try { MON.decoder.close(); } catch (e) { /* ignore */ } MON.decoder = null; }
    teardownMse();
    MON.mode = "shot";
    MON.engine = null;
    img.onerror = null;
    img.removeAttribute("src");
    img.style.display = "none";
    video.style.display = "none";
    canvas.style.display = "none";
    clearInterval(MON.timer);
    MON.timer = setInterval(tick, 500);
    $("#s-state").textContent = "截图模式（2fps）";
    $("#s-extra").textContent = hint || "设备未开启实时流";
  }
  // 降级轮询：每 5 秒探测一次实时流是否恢复
  async function tick() {
    if (MON.mode !== "shot" || !MON.device || $("#w-dev").value !== MON.device) return;
    MON.busy = true;
    if (++MON.probe % 10 === 0) {
      const eng = pickEngine();
      if (eng) {
        MON.busy = false;
        clearInterval(MON.timer);
        MON.timer = null;
        MON.mode = "idle";
        startVideo(MON.device, eng);
        return;
      }
    }
    try { await grabFrame(MON.device); } catch (e) { /* silent */ }
    finally { MON.busy = false; }
  }
  // 单帧抓取：仅降级截图模式使用
  async function grabFrame(devId, alert) {
    if (MON.mode !== "shot") return;
    const t0 = performance.now();
    const url = `/api/devices/${devId}/screen?q=${quality}&w=720`;
    try {
      const resp = await fetch(url, { credentials: "same-origin" });
      if (!resp.ok) {
        const data = await resp.json().catch(() => ({}));
        throw new Error(data.error || `HTTP ${resp.status}`);
      }
      const blob = await resp.blob();
      $("#s-latency").textContent = Math.round(performance.now() - t0) + " ms";
      MON.frames++;
      const old = img.src;
      img.src = URL.createObjectURL(blob);
      img.style.display = "block";
      wrap.classList.add("live");
      $("#mirror-empty").style.display = "none";
      if (old.startsWith("blob:")) URL.revokeObjectURL(old);
    } catch (e) {
      $("#s-state").textContent = "连接失败";
      $("#s-extra").textContent = e.message;
      if (alert) toast(e.message, true);
    }
  }
  // 统计采样（每秒）：视频模式直接用解码帧计数
  const sigCanvas = document.createElement("canvas");
  sigCanvas.width = 16; sigCanvas.height = 16;
  const sigCtx = sigCanvas.getContext("2d");
  function sampleStats() {
    if (!MON.device) return;
    if (MON.mode === "video") {
      $("#s-state").textContent = (MON.ws && MON.ws.readyState === 1)
        ? (MON.engine === "webcodecs" ? "H.264 实时流（WebCodecs 硬解码）" : "H.264 实时流（MSE 硬解码）")
        : "重连中";
    } else if (MON.mode === "shot" && img.naturalWidth > 0) {
      try {
        sigCtx.drawImage(img, 0, 0, 16, 16);
        const sig = sigCanvas.toDataURL();
        if (sig !== MON.lastSig) { MON.frames++; MON.lastSig = sig; }
      } catch (e) { /* 未就绪 */ }
    }
    $("#s-frames").textContent = MON.frames;
  }
  // ---- H.264 NAL 工具 ----
  // AnnexB → NAL 数组（识别 00 00 01 / 00 00 00 01 起始码）
  function splitNals(u8) {
    const nals = [];
    let i = 0;
    while (i < u8.length - 2) {
      if (u8[i] === 0 && u8[i + 1] === 0 && u8[i + 2] === 1) {
        let j = i + 3;
        let end = u8.length;
        for (let k = j; k < u8.length - 2; k++) {
          if (u8[k] === 0 && u8[k + 1] === 0 && u8[k + 2] === 1) { end = k; break; }
        }
        nals.push(u8.subarray(j, end));
        i = end;
      } else {
        i++;
      }
    }
    return nals;
  }
  // AnnexB → AVCC（4 字节长度前缀，WebCodecs description 模式所需格式）
  function annexbToAvcc(u8) {
    const nals = splitNals(u8);
    let size = 0;
    nals.forEach(n => size += 4 + n.length);
    const out = new Uint8Array(size);
    let o = 0;
    nals.forEach(n => {
      out[o] = (n.length >>> 24) & 255;
      out[o + 1] = (n.length >>> 16) & 255;
      out[o + 2] = (n.length >>> 8) & 255;
      out[o + 3] = n.length & 255;
      out.set(n, o + 4);
      o += 4 + n.length;
    });
    return out;
  }
  // SPS+PPS → AVCDecoderConfigurationRecord
  function buildAvcDescription(sps, pps) {
    const out = new Uint8Array(11 + sps.length + pps.length);
    out[0] = 1;
    out[1] = sps[1]; out[2] = sps[2]; out[3] = sps[3];
    out[4] = 0xFC | 3; out[5] = 0xE0 | 1;
    out[6] = sps.length >>> 8; out[7] = sps.length & 255;
    out.set(sps, 8);
    const o = 8 + sps.length;
    out[o] = 1;
    out[o + 1] = pps.length >>> 8; out[o + 2] = pps.length & 255;
    out.set(pps, o + 3);
    return out;
  }
  // ---- MSE 回退：AnnexB H.264 → fMP4 实时重封装 → MediaSource 硬解 ----
  // 兼容不支持 WebCodecs 的浏览器（Firefox / 旧内核 / 国产壳浏览器等）
  function bytesU32(v) { return new Uint8Array([(v >>> 24) & 255, (v >>> 16) & 255, (v >>> 8) & 255, v & 255]); }
  function bytesU16(v) { return new Uint8Array([(v >>> 8) & 255, v & 255]); }
  function bytesStr(s) { const b = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) b[i] = s.charCodeAt(i); return b; }
  function bytesJoin(list) {
    let len = 0; list.forEach(a => len += a.length);
    const out = new Uint8Array(len);
    let o = 0; list.forEach(a => { out.set(a, o); o += a.length; });
    return out;
  }
  function mp4Box(type, ...parts) {
    const body = bytesJoin(parts);
    const out = new Uint8Array(8 + body.length);
    out.set(bytesU32(8 + body.length), 0);
    out.set(bytesStr(type), 4);
    out.set(body, 8);
    return out;
  }
  const MP4_MATRIX = bytesJoin([
    bytesU32(0x00010000), bytesU32(0), bytesU32(0),
    bytesU32(0), bytesU32(0x00010000), bytesU32(0),
    bytesU32(0), bytesU32(0), bytesU32(0x40000000)]);
  const F4 = () => new Uint8Array(4); // version 0 + flags 0

  // ftyp + moov 初始化段（含 avcC：SPS/PPS）
  function buildMp4Init(sps, pps, width, height) {
    const ftyp = mp4Box("ftyp", bytesStr("isom"), bytesU32(512),
      bytesStr("isom"), bytesStr("iso2"), bytesStr("avc1"), bytesStr("mp41"));
    const mvhd = mp4Box("mvhd", bytesJoin([
      F4(), bytesU32(0), bytesU32(0), bytesU32(1000), bytesU32(0),
      bytesU32(0x00010000), bytesU16(0x0100), new Uint8Array(10),
      MP4_MATRIX, new Uint8Array(24), bytesU32(2)]));
    const tkhd = mp4Box("tkhd", bytesJoin([
      new Uint8Array([0, 0, 0, 3]), bytesU32(0), bytesU32(0),
      bytesU32(1), bytesU32(0), bytesU32(0), new Uint8Array(8),
      bytesU16(0), bytesU16(0), bytesU16(0), new Uint8Array(2),
      MP4_MATRIX, bytesU32(width << 16), bytesU32(height << 16)]));
    const mdhd = mp4Box("mdhd", bytesJoin([
      F4(), bytesU32(0), bytesU32(0), bytesU32(90000), bytesU32(0),
      bytesU16(0x55c4), bytesU16(0)]));
    const hdlr = mp4Box("hdlr", bytesJoin([
      F4(), bytesU32(0), bytesStr("vide"), new Uint8Array(12),
      bytesStr("VideoHandler"), new Uint8Array([0])]));
    const avc1 = mp4Box("avc1", bytesJoin([
      new Uint8Array(6), bytesU16(1),
      new Uint8Array(16),
      bytesU16(width), bytesU16(height),
      bytesU32(0x00480000), bytesU32(0x00480000),
      bytesU32(0), bytesU16(1), new Uint8Array(32),
      bytesU16(0x0018), bytesU16(0xffff)]),
      mp4Box("avcC", buildAvcDescription(sps, pps)));
    const stbl = mp4Box("stbl",
      mp4Box("stsd", bytesJoin([F4(), bytesU32(1), avc1])),
      mp4Box("stts", bytesJoin([F4(), bytesU32(0)])),
      mp4Box("stsc", bytesJoin([F4(), bytesU32(0)])),
      mp4Box("stsz", bytesJoin([F4(), bytesU32(0), bytesU32(0)])),
      mp4Box("stco", bytesJoin([F4(), bytesU32(0)])));
    const minf = mp4Box("minf",
      mp4Box("vmhd", bytesJoin([new Uint8Array([0, 0, 0, 1]), bytesU16(0), bytesU16(0), bytesU16(0), bytesU16(0)])),
      mp4Box("dinf", mp4Box("dref", bytesJoin([F4(), bytesU32(1),
        mp4Box("url ", new Uint8Array([0, 0, 0, 1]))]))),
      stbl);
    const trak = mp4Box("trak", tkhd, mp4Box("mdia", mdhd, hdlr, minf));
    return bytesJoin([ftyp, mp4Box("moov", mvhd, trak)]);
  }
  // 单帧媒体段：moof(mfhd+traf) + mdat
  function buildMp4Segment(avcc, dts, isKey, dur, seq) {
    const mfhd = mp4Box("mfhd", bytesJoin([F4(), bytesU32(seq)]));
    const tfhd = mp4Box("tfhd", bytesJoin([F4(), bytesU32(0x020000), bytesU32(1)]));
    const tfdt = mp4Box("tfdt", bytesJoin([new Uint8Array([1, 0, 0, 0]),
      bytesU32(Math.floor(dts / 4294967296)), bytesU32(dts % 4294967296)]));
    const trun = mp4Box("trun", bytesJoin([
      F4(), bytesU32(0x000701), bytesU32(1), bytesU32(0),
      bytesU32(dur), bytesU32(avcc.length),
      bytesU32(isKey ? 0x02000000 : 0x01010000)]));
    const moof = mp4Box("moof", mfhd, mp4Box("traf", tfhd, tfdt, trun));
    const mdat = mp4Box("mdat", avcc);
    const off = moof.length + 8; // data_offset：moof 起点到 mdat payload
    trun[16] = (off >>> 24) & 255; trun[17] = (off >>> 16) & 255;
    trun[18] = (off >>> 8) & 255; trun[19] = off & 255;
    return bytesJoin([moof, mdat]);
  }
  function makeRemuxer(sps, pps, w, h) {
    let lastDts = null, lastDur = 3000, seq = 0;
    return {
      init: buildMp4Init(sps, pps, w || 1280, h || 720),
      segment(avcc, ptsUs, isKey) {
        const dts = Math.round(ptsUs * 90000 / 1e6);
        let dur = lastDur;
        if (lastDts !== null) {
          dur = dts - lastDts;
          if (dur <= 0 || dur > 90000) dur = lastDur; else lastDur = dur;
        }
        lastDts = dts;
        return buildMp4Segment(avcc, dts, isKey, dur, ++seq);
      },
    };
  }
  function teardownMse() {
    MON.mseReady = false;
    MON.mseSb = null;
    MON.remux = null;
    MON.msePend = [];
    if (video.src) {
      try { video.pause(); } catch (e) { /* ignore */ }
      video.removeAttribute("src");
      try { video.load(); } catch (e) { /* ignore */ }
    }
    MON.mseMs = null;
  }
  async function setupMse(devId, sps, pps) {
    const codec = "avc1." + [sps[1], sps[2], sps[3]]
      .map(b => b.toString(16).padStart(2, "0")).join("");
    vlog("mse setup", codec);
    if (!window.MediaSource || !MediaSource.isTypeSupported(`video/mp4; codecs="${codec}"`)) {
      throw new Error(`浏览器不支持 ${codec}（MSE）`);
    }
    MON.remux = makeRemuxer(sps, pps,
      MON.vmeta ? MON.vmeta.content[0] : 0, MON.vmeta ? MON.vmeta.content[1] : 0);
    MON.msePend = [];
    const ms = new MediaSource();
    MON.mseMs = ms;
    video.src = URL.createObjectURL(ms);
    vlog("mse src assigned");
    await new Promise((res, rej) => {
      ms.addEventListener("sourceopen", () => { vlog("mse sourceopen"); res(); }, { once: true });
      setTimeout(() => { vlog("mse sourceopen TIMEOUT"); rej(new Error("MediaSource 打开超时")); }, 5000);
    });
    const sb = ms.addSourceBuffer(`video/mp4; codecs="${codec}"`);
    sb.mode = "segments";
    MON.mseSb = sb;
    MON.mseQ = [];
    sb.onerror = () => {
      vlog("sb error");
      if (MON.device === devId && MON.mode === "video") degrade(devId, "MSE 解码错误");
    };
    video.onerror = () => {
      const c = video.error ? video.error.code : -1;
      vlog("video error code=" + c);
      if (MON.device === devId && MON.mode === "video") degrade(devId, "MSE 视频错误 code=" + c);
    };
    await mseAppendNow(MON.remux.init);
    MON.mseReady = true;
    video.style.display = "block";
    img.style.display = "none";
    $("#mirror-empty").style.display = "none";
    video.play().catch(() => {});
    const pend = MON.msePend; MON.msePend = [];
    pend.forEach(f => mseFrame(f.avcc, f.pts, f.key));
    msePump();
  }
  function mseAppendNow(data) {
    return new Promise(res => {
      const sb = MON.mseSb;
      try { sb.appendBuffer(data); } catch (e) { vlog("init append fail " + e.message); res(); return; }
      sb.addEventListener("updateend", res, { once: true });
    });
  }
  function mseFrame(avcc, pts, isKey) {
    if (!MON.mseReady) {
      // 初始化期间缓存帧（上限 300 帧防内存膨胀）
      if (MON.msePend.length < 300) MON.msePend.push({ avcc, pts, key: isKey });
      return;
    }
    const q = MON.mseQ;
    if (q.length > 120) {
      if (!isKey) return;               // 拥塞丢非关键帧，等下个关键帧重同步
      q.length = 0;                     // 关键帧到来，清队重同步
    }
    MON.mseQ = [];
    q.push(MON.remux.segment(avcc, pts, isKey));
    MON.frames++;
    msePump();
  }
  function msePump() {
    const sb = MON.mseSb;
    if (!sb || sb.updating || sb.error) return;
    const q = MON.mseQ;
    while (!sb.updating && q.length) {
      try { sb.appendBuffer(q.shift()); }
      catch (e) { vlog("append fail " + e.message); q.length = 0; return; }
    }
    if (sb.updating) sb.addEventListener("updateend", msePump, { once: true });
    catchUp();
  }
  // 追实时边缘：缓冲过多则清旧，播放落后则跳到最新
  function catchUp() {
    const v = video, sb = MON.mseSb;
    if (!sb || sb.updating || !v.buffered.length || v.seeking) return;
    const end = v.buffered.end(v.buffered.length - 1);
    if (end - v.currentTime > 5) {
      try { sb.remove(0, end - 1); } catch (e) { /* ignore */ }
      return;
    }
    if (v.paused) v.play().catch(() => {});
    if (end - v.currentTime > 0.6) v.currentTime = end - 0.15;
  }
  function imgToScreen(cx, cy, el) {
    const nw = el.videoWidth || el.naturalWidth, nh = el.videoHeight || el.naturalHeight;
    if (!nw || !nh) return null;
    const r = el.getBoundingClientRect();
    if (cx < r.left || cx > r.right || cy < r.top || cy > r.bottom) return null;
    // object-fit: contain 存在留边，需映射到实际渲染的图像区域
    const scale = Math.min(r.width / nw, r.height / nh);
    const drawW = nw * scale, drawH = nh * scale;
    const offX = r.left + (r.width - drawW) / 2, offY = r.top + (r.height - drawH) / 2;
    if (cx < offX || cx > offX + drawW || cy < offY || cy > offY + drawH) return null;
    const x = Math.round((cx - offX) / drawW * nw);
    const y = Math.round((cy - offY) / drawH * nh);
    return { x, y };
  }
}

async function control(devRowId, tool, args) {
  const r = await api(`/api/devices/${devRowId}/control`, { method: "POST", body: { tool, args } });
  if (r.image) { /* 部分工具回传截图，暂不展示 */ }
  return r;
}

async function sendKey(devRowId, key) {
  if (!devRowId) { toast("请先绑定设备", true); return; }
  try {
    await control(devRowId, "key", { key });
    recStep({ type: "key", key });
    toast(`已发送 ${key}`);
  } catch (e) { toast(e.message, true); }
}

// ---------------------------------------------------------------- 网页录制面板

function recStepText(s) {
  if (s.type === "wait") return `等待 ${s.ms}ms`;
  if (s.type === "key") return `按键 ${s.key}`;
  if (s.type === "long_press") return `长按 (${s.x}, ${s.y}) · ${s.duration}ms`;
  if (s.type === "swipe") return `滑动 (${s.x1},${s.y1}) → (${s.x2},${s.y2}) · ${s.duration}ms`;
  return `点击 (${s.x}, ${s.y})`;
}

/** 停止录制并（可选）打开录制面板 */
function stopRecording(openPanel) {
  if (!REC.on) return;
  REC.on = false;
  const btn = $("#btn-rec");
  if (btn) { btn.textContent = "● 开始录制"; btn.classList.remove("orange"); }
  toast(`录制结束，共 ${REC.steps.length} 步${REC.steps.length ? "，可保存" : ""}`);
  if (openPanel && REC.steps.length) openRecPanel();
}

/** 录制面板：当前步骤列表（可删）+ 保存 + 已保存录制（运行/删除） */
function openRecPanel(devRowId) {
  const rowId = devRowId || REC.dev || $("#w-dev")?.value;
  const dev = (window.__wbDevices || []).find(d => String(d.id) === String(rowId));
  const devStr = dev ? dev.deviceId : "";
  const listHtml = () => REC.steps.length ? REC.steps.map((s, i) => `
    <div class="tpl-item"><div class="tpl-info"><span class="tpl-name">${i + 1}. ${recStepText(s)}</span></div>
      <div class="tpl-actions"><button class="btn tiny danger" data-recdel="${i}">删除</button></div></div>`).join("")
    : `<div class="empty-tip">还没有步骤：点「开始录制」后在监控画面上操作</div>`;
  const savedHtml = recs => recs.length ? recs.map(r => `
    <div class="tpl-item" data-rname="${esc(r.name)}">
      <div class="tpl-info"><span class="tpl-name">${esc(r.name)}</span>
        <span class="tpl-meta">${r.stepsCount} 步</span></div>
      <div class="tpl-actions">
        <button class="btn tiny orange" data-recrun="${esc(r.name)}">运行</button>
        <button class="btn tiny" data-recmk="${esc(r.name)}">开源</button>
        <button class="btn tiny danger" data-recdel="${esc(r.name)}">删除</button>
      </div></div>`).join("")
    : `<div class="empty-tip">这台设备还没有保存的录制。保存后的录制可以在「流程编排」画布里插入编辑。</div>`;
  showModal("屏幕录制", `
    <div style="margin-bottom:8px"><b>本次录制</b><span class="tpl-meta" style="margin-left:8px">${REC.on ? "录制中" : `${REC.steps.length} 步`}</span></div>
    <div class="tpl-list" id="rec-cur">${listHtml()}</div>
    <div style="display:flex;gap:8px;margin:10px 0 4px">
      <button class="btn tiny" id="rec-clear" ${REC.steps.length ? "" : "disabled"}>清空</button>
      <button class="btn tiny" id="rec-save" ${REC.steps.length ? "" : "disabled"}>保存录制</button>
      ${REC.on ? `<button class="btn tiny orange" id="rec-stop">停止录制</button>` : ""}
    </div>
    <div style="margin:14px 0 8px"><b>已保存录制</b>${devStr ? "" : `<span class="tpl-meta" style="margin-left:8px">（未识别设备）</span>`}</div>
    <div class="tpl-list" id="rec-saved"><div class="empty-tip">加载中…</div></div>
    <div class="tpl-tip">录制保存的是屏幕物理坐标，回放/定时任务请在同一台设备上执行；插入流程画布后会自动换算成归一化坐标。</div>`);

  const renderSaved = async () => {
    if (!devStr) { $("#rec-saved").innerHTML = `<div class="empty-tip">未识别设备</div>`; return; }
    try {
      const r = await api(`/api/records?device=${encodeURIComponent(devStr)}`);
      $("#rec-saved").innerHTML = savedHtml(r.records || []);
    } catch (e) { $("#rec-saved").innerHTML = `<div class="empty-tip">${esc(e.message)}</div>`; }
    $$("#rec-saved [data-recrun]").forEach(b => b.onclick = async () => {
      try {
        const r = await api("/api/records/run", { method: "POST", body: { deviceId: +rowId, name: b.dataset.recrun } });
        toast(r.success ? `「${b.dataset.recrun}」执行完成` : `执行失败：${(r.log || [""])[0]}`, !r.success);
      } catch (e) { toast(e.message, true); }
    });
    $$("#rec-saved [data-recmk]").forEach(b => b.onclick = async () => {
      if (typeof openMarketPublishDialog !== "function") { toast("脚本市场未加载", true); return; }
      try {
        const doc = await api(`/api/records?device=${encodeURIComponent(devStr)}&name=${encodeURIComponent(b.dataset.recmk)}`);
        if (!doc || !Array.isArray(doc.steps)) throw new Error("录制不存在");
        openMarketPublishDialog({ kind: "record", defaultTitle: b.dataset.recmk,
          payload: { screen: doc.screen, steps: doc.steps } });
      } catch (e) { toast(e.message, true); }
    });
    $$("#rec-saved [data-recdel]").forEach(b => b.onclick = async () => {
      if (!(await uiConfirm(`删除录制「${b.dataset.recdel}」？`))) return;
      await api(`/api/records/${encodeURIComponent(devStr)}/${encodeURIComponent(b.dataset.recdel)}`, { method: "DELETE" });
      toast("已删除"); renderSaved();
    });
  };
  renderSaved();

  $$("#rec-cur [data-recdel]").forEach(b => b.onclick = () => {
    REC.steps.splice(+b.dataset.recdel, 1);
    b.closest(".tpl-item").remove();
    const btn = $("#btn-rec"); if (btn) btn.textContent = REC.on ? `■ 录制中（${REC.steps.length} 步）` : "● 开始录制";
  });
  $("#rec-clear").onclick = () => {
    REC.steps = []; REC.lastAt = 0;
    $("#rec-cur").innerHTML = listHtml();
    $$("#rec-cur [data-recdel]").forEach(b => b.onclick = () => {
      REC.steps.splice(+b.dataset.recdel, 1); b.closest(".tpl-item").remove();
    });
    const btn = $("#btn-rec"); if (btn) btn.textContent = REC.on ? "■ 录制中（0 步）" : "● 开始录制";
  };
  $("#rec-save").onclick = async () => {
    const name = (await uiPrompt("给这个录制起个名字：", `录制${new Date().getMonth() + 1}${new Date().getDate()}-${REC.steps.length}步`));
    if (!name || !name.trim()) return;
    if (!devStr) { toast("未识别设备，无法保存", true); return; }
    try {
      await api("/api/records/save", { method: "POST", body: {
        device: devStr, name: name.trim(),
        doc: { screen: REC.screen, steps: REC.steps } } });
      toast("录制已保存：可在流程编排画布「工具库」里插入");
      renderSaved();
    } catch (e) { toast(e.message, true); }
  };
  const stopBtn = $("#rec-stop");
  if (stopBtn) stopBtn.onclick = () => { stopRecording(false); closeModal(); };
}

// ---------------------------------------------------------------- 定时任务

async function renderTasks(view) {
  view.innerHTML = `
    <div class="page-title">定时任务</div>
    <div class="page-sub">把录制回放或动作序列编排成定时任务，平台自动执行并留痕</div>
    <div class="panel"><h3>新建任务</h3>
      <div class="form-grid">
        <div class="field"><label>任务名称</label><input id="t-name" placeholder="例如：每日签到"></div>
        <div class="field"><label>执行设备</label><select id="t-dev"><option>加载中…</option></select></div>
        <div class="field"><label>任务类型</label>
          <select id="t-kind">
            <option value="recording">录制回放（执行手机上已保存的录制）</option>
            <option value="record">网页录制（执行工作台「屏幕录制」里保存的录制）</option>
            <option value="actions">动作序列（JSON 步骤）</option>
            <option value="flow">流程画布（执行平台「流程编排」里保存的流程）</option>
          </select></div>
        <div class="field"><label>调度</label>
          <div style="display:flex;gap:8px">
            <select id="t-sch-type" style="flex:1">
              <option value="every">每隔 N 分钟</option>
              <option value="daily">每天定点</option>
            </select>
            <input id="t-sch-val" style="flex:1" placeholder="间隔分钟 / 08:30">
          </div></div>
        <div class="field full"><label id="t-payload-label">录制名称（手机「录制回放」里保存的名字）</label>
          <input id="t-payload" placeholder="例如 1111"></div>
      </div>
      <button class="btn orange" id="t-create">创建任务</button>
    </div>
    <div class="panel"><h3>任务列表</h3><div id="task-list"><div class="empty-tip">加载中…</div></div></div>`;

  const payloadLabel = () => {
    const k = $("#t-kind").value;
    $("#t-payload-label").textContent = k === "recording"
      ? "录制名称（手机「录制回放」里保存的名字）"
      : k === "record"
        ? "网页录制名称（工作台「屏幕录制」里保存的名字）"
        : k === "flow"
          ? "流程 ID（流程编排页保存流程后，左侧列表链接 #/flows 可见，创建流程时响应里也有）"
          : "动作序列 JSON（例如 [{\"type\":\"key\",\"key\":\"back\"}]）";
    $("#t-payload").placeholder = k === "recording" ? "例如 1111"
      : k === "record" ? "例如 录制1224-6步"
      : k === "flow" ? "例如 1（流程编排页创建的流程 ID）"
      : '[{"type":"tap","x":540,"y":1200},{"type":"wait","ms":1000}]';
  };
  $("#t-kind").onchange = payloadLabel;
  payloadLabel();

  const loadDevices = async () => {
    try {
      const devices = (await api("/api/devices")).devices;
      $("#t-dev").innerHTML = devices.length
        ? devices.map(d => `<option value="${d.id}">${esc(devLabel(d))}</option>`).join("")
        : "<option value=''>（尚未绑定设备）</option>";
    } catch (e) { /* ignore */ }
  };

  const load = async () => {
    const box = $("#task-list");
    try {
      const tasks = (await api("/api/tasks")).tasks;
      if (!tasks.length) { box.innerHTML = `<div class="empty-tip">还没有任务，先在上面创建一个</div>`; return; }
      box.innerHTML = `<table class="list"><thead><tr>
        <th>任务</th><th>设备</th><th>类型</th><th>调度</th><th>上次 / 下次</th><th>状态</th><th>操作</th>
      </tr></thead><tbody>${tasks.map(t => {
        const sch = t.schedule.startsWith("every:")
          ? `每隔 ${t.schedule.slice(6)} 分钟`
          : `每天 ${t.schedule.slice(6)}`;
        return `<tr>
          <td><b>${esc(t.name)}</b></td>
          <td>${esc(t.deviceName || t.deviceId)}</td>
          <td>${t.kind === "recording" ? "录制回放" : t.kind === "record" ? "网页录制" : t.kind === "flow" ? "流程画布" : "动作序列"}</td>
          <td>${sch}</td>
          <td>${fmtTs(t.lastRun)}<br><span style="color:var(--muted);font-size:11px">下次 ${fmtTs(t.nextRun)}</span></td>
          <td><label class="switch"><input type="checkbox" data-en="${t.id}" ${t.enabled ? "checked" : ""}><span class="track"></span></label></td>
          <td>
            <button class="btn small orange" data-run="${t.id}">立即运行</button>
            <button class="btn small" data-his="${t.id}">运行记录</button>
            <button class="btn small danger" data-del="${t.id}">删除</button>
          </td>
        </tr>`;
      }).join("")}</tbody></table>`;
      $$("input[data-en]", box).forEach(el => el.onchange = async () => {
        await api(`/api/tasks/${el.dataset.en}`, { method: "PATCH", body: { enabled: el.checked } });
        toast(el.checked ? "任务已启用" : "任务已停用");
        load();
      });
      $$("button[data-del]", box).forEach(b => b.onclick = async () => {
        if (!(await uiConfirm("确定删除该任务？"))) return;
        await api(`/api/tasks/${b.dataset.del}`, { method: "DELETE" });
        toast("已删除"); load();
      });
      $$("button[data-run]", box).forEach(b => b.onclick = async () => {
        b.disabled = true; b.textContent = "执行中…";
        try {
          const r = await api(`/api/tasks/${b.dataset.run}/run`, { method: "POST" });
          toast(r.success ? "执行成功" : `执行失败：${r.detail?.slice(0, 80)}`, !r.success);
        } catch (e) { toast(e.message, true); }
        b.disabled = false; b.textContent = "立即运行";
        load();
      });
      $$("button[data-his]", box).forEach(b => b.onclick = async () => {
        const r = await api(`/api/tasks/${b.dataset.his}/runs`);
        showModal("运行记录（最近 30 次）", r.runs.length ? `<table class="list">
          <thead><tr><th>开始</th><th>结束</th><th>状态</th><th>详情</th></tr></thead><tbody>${
          r.runs.map(run => `<tr>
            <td>${fmtTs(run.started)}</td><td>${fmtTs(run.finished)}</td>
            <td><span class="badge ${run.status === "ok" ? "ok" : run.status === "failed" ? "fail" : "gray"}">${run.status}</span></td>
            <td style="max-width:280px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap" title="${esc(run.detail || "")}">${esc(run.detail || "—")}</td>
          </tr>`).join("")}</tbody></table>` : `<div class="empty-tip">还没有运行记录</div>`);
      });
    } catch (e) {
      box.innerHTML = `<div class="empty-tip">${esc(e.message)}</div>`;
    }
  };

  $("#t-create").onclick = async () => {
    const type = $("#t-sch-type").value;
    const val = $("#t-sch-val").value.trim();
    const schedule = type === "every" ? `every:${parseInt(val, 10)}` : `daily:${val}`;
    let payload = $("#t-payload").value.trim();
    if ($("#t-kind").value === "actions") {
      try { payload = JSON.stringify(JSON.parse(payload)); } catch (e) { toast("动作序列不是合法 JSON", true); return; }
    }
    try {
      const r = await api("/api/tasks", {
        method: "POST",
        body: { name: $("#t-name").value.trim(), kind: $("#t-kind").value,
                schedule, deviceId: +$("#t-dev").value, payload },
      });
      toast(r.message || "创建成功");
      $("#t-name").value = ""; $("#t-payload").value = "";
      load();
    } catch (e) { toast(e.message, true); }
  };

  await loadDevices();
  await load();
}

// ---------------------------------------------------------------- 平台设置（每个用户的大模型配置）

async function renderSettings(view) {
  view.innerHTML = `
    <div class="page-title">平台设置</div>
    <div class="page-sub">大模型（AI 图片理解）按账号独立配置，流程画布的 AI 判断节点会使用这里的配置</div>
    <div class="panel"><h3>大模型配置 <span class="llm-source" id="llm-source"></span></h3>
      <div class="form-grid">
        <div class="field"><label>接口地址（OpenAI 兼容 Base URL）</label>
          <input id="llm-base" placeholder="https://ark.cn-beijing.volces.com/api/v3"></div>
        <div class="field"><label>模型名称</label>
          <input id="llm-model" placeholder="glm-5-3-flash-260828"></div>
        <div class="field"><label>API Key</label>
          <div class="pwd-wrap">
            <input id="llm-key" type="text" class="pwd-input masked" autocomplete="new-password"
                   autocapitalize="off" spellcheck="false" placeholder="">
            <button type="button" class="pwd-eye" id="llm-key-eye" title="显示 API Key"
                    aria-label="显示 API Key" aria-pressed="false"></button>
          </div>
          <div class="field-tip">留空表示不修改已保存的 Key；支持任何 OpenAI 兼容接口（火山方舟、GLM、DeepSeek 等）</div></div>
      </div>
      <div class="llm-btns">
        <button class="btn primary" id="llm-save">保存配置</button>
        <button class="btn" id="llm-test">测试连接</button>
        <button class="btn danger-ghost" id="llm-clear">清除密钥</button>
      </div>
      <div class="llm-test-result" id="llm-test-result"></div>
      <div class="llm-help">说明：AI 判断节点执行时会截屏发给该模型并要求回答「是/否」以决定流程走向。
        未配置时使用服务端默认配置；配置后以当前账号的配置为准。密钥保存在平台数据库中，仅本人可用。</div>
    </div>`;

  const keyInput = $("#llm-key");
  const eyeBtn = $("#llm-key-eye");
  const resultBox = $("#llm-test-result");

  // API Key 输入框：默认打码显示，右侧小眼睛可切换明文（不用 type=password，避免浏览器把登录密码自动填进来）
  const CAN_MASK = (() => {
    try { return !!(window.CSS && CSS.supports && CSS.supports("-webkit-text-security", "disc")); }
    catch (e) { return false; }
  })();
  const EYE_ON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z"/><circle cx="12" cy="12" r="3"/></svg>';
  const EYE_OFF = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z"/><circle cx="12" cy="12" r="3"/><path d="M3 3l18 18"/></svg>';
  let keyShown = false;
  function setKeyShown(v) {
    keyShown = !!v;
    if (!CAN_MASK) keyInput.type = keyShown ? "text" : "password";
    keyInput.classList.toggle("masked", !keyShown && CAN_MASK);
    eyeBtn.innerHTML = keyShown ? EYE_OFF : EYE_ON;
    const tip = keyShown ? "隐藏 API Key" : "显示 API Key";
    eyeBtn.title = tip;
    eyeBtn.setAttribute("aria-label", tip);
    eyeBtn.setAttribute("aria-pressed", keyShown ? "true" : "false");
    eyeBtn.classList.toggle("on", keyShown);
  }
  keyInput.value = "";
  setKeyShown(false);
  eyeBtn.onclick = () => setKeyShown(!keyShown);

  async function load() {
    try {
      const r = await api("/api/settings/llm");
      $("#llm-base").value = r.baseUrl || "";
      $("#llm-model").value = r.model || "";
      keyInput.placeholder = r.hasKey ? `已保存：${r.keyMasked}（留空则不修改）` : "尚未配置 API Key";
      $("#llm-source").textContent = r.source === "user" ? "当前使用：我的配置" : "当前使用：服务端默认配置";
    } catch (e) { toast(e.message, true); }
  }

  $("#llm-save").onclick = async () => {
    try {
      const r = await api("/api/settings/llm", { method: "POST", body: {
        baseUrl: $("#llm-base").value.trim(),
        model: $("#llm-model").value.trim(),
        apiKey: keyInput.value.trim(),
      }});
      keyInput.value = "";
      setKeyShown(false);
      resultBox.textContent = "";
      toast(r.message || "已保存");
      await load();
    } catch (e) { toast(e.message, true); }
  };

  $("#llm-test").onclick = async () => {
    const btn = $("#llm-test");
    btn.disabled = true; btn.textContent = "测试中…";
    resultBox.textContent = ""; resultBox.className = "llm-test-result";
    try {
      const r = await api("/api/settings/llm/test", { method: "POST", body: {
        baseUrl: $("#llm-base").value.trim(),
        model: $("#llm-model").value.trim(),
        apiKey: keyInput.value.trim(),
      }});
      resultBox.textContent = r.message || "";
      resultBox.classList.add(r.success ? "ok" : "fail");
    } catch (e) {
      resultBox.textContent = e.message;
      resultBox.classList.add("fail");
    } finally {
      btn.disabled = false; btn.textContent = "测试连接";
    }
  };

  $("#llm-clear").onclick = async () => {
    if (!(await uiConfirm("确定清除已保存的 API Key？清除后回退到服务端默认配置。"))) return;
    try {
      await api("/api/settings/llm", { method: "POST", body: { clearKey: true } });
      toast("密钥已清除");
      await load();
    } catch (e) { toast(e.message, true); }
  };

  await load();
}

// ---------------------------------------------------------------- 执行记录（通知 + 截图浏览）

function _fmtTs(ts) {
  if (!ts) return "—";
  const d = new Date(ts * 1000);
  const p = n => String(n).padStart(2, "0");
  return `${d.getMonth() + 1}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

async function renderHistory(view) {
  view.innerHTML = `
    <div class="page-title">执行记录</div>
    <div class="page-sub">流程与定时任务运行通知 · 截图存档在线浏览（挂机跑完来这里看结果）</div>
    <div class="panel"><h3>流程执行通知 <button class="btn tiny" id="hi-refresh">刷新</button></h3>
      <div id="hi-flows"><div class="empty-tip">加载中…</div></div></div>
    <div class="panel"><h3>定时任务运行</h3><div id="hi-tasks"><div class="empty-tip">加载中…</div></div></div>
    <div class="panel"><h3>截图存档 <span class="pts-count" id="hi-shot-count"></span></h3>
      <div id="hi-shots"><div class="empty-tip">加载中…</div></div>
      <div class="field-tip">截图来自流程画布的「截图存档」节点，按设备归档，最新在前。</div></div>`;

  const loadAll = async () => {
    let hist = null, screens = null;
    try { hist = await api("/api/history"); } catch (e) { toast(e.message, true); }
    try { screens = await api("/api/screens"); } catch (e) { /* ignore */ }

    const fbox = $("#hi-flows");
    if (hist) {
      const fs = hist.flows || [];
      fbox.innerHTML = fs.length ? `<table class="list"><thead><tr>
          <th>时间</th><th>流程</th><th>设备</th><th>结果</th><th>日志摘要</th></tr></thead><tbody>${
        fs.map(f => `<tr class="${f.ok ? "" : "row-fail"}">
          <td>${_fmtTs(f.ts)}</td><td><b>${esc(f.action.replace("flow:", ""))}</b></td>
          <td>${esc(f.device || "")}</td>
          <td><span class="dot ${f.ok ? "on" : "off"}"></span>${f.ok ? "成功" : "失败"}</td>
          <td class="hist-detail" title="${esc(f.detail || "")}">${esc((f.detail || "").slice(0, 120))}</td>
        </tr>`).join("")}</tbody></table>` : `<div class="empty-tip">还没有流程执行记录：去「流程编排」运行一个流程</div>`;

      const ts = hist.tasks || [];
      $("#hi-tasks").innerHTML = ts.length ? `<table class="list"><thead><tr>
          <th>开始时间</th><th>任务</th><th>状态</th><th>详情</th></tr></thead><tbody>${
        ts.map(t => `<tr class="${t.status === "ok" ? "" : "row-fail"}">
          <td>${_fmtTs(t.started)}</td><td><b>${esc(t.task)}</b></td>
          <td><span class="dot ${t.status === "ok" ? "on" : "off"}"></span>${t.status === "running" ? "运行中" : t.status === "ok" ? "成功" : "失败"}</td>
          <td class="hist-detail" title="${esc(t.detail || "")}">${esc((t.detail || "").slice(0, 120))}</td>
        </tr>`).join("")}</tbody></table>` : `<div class="empty-tip">还没有定时任务运行记录</div>`;
    }

    const sbox = $("#hi-shots");
    const list = (screens && screens.screens) || [];
    $("#hi-shot-count").textContent = list.length ? `共 ${list.length} 张` : "";
    sbox.innerHTML = list.length ? `<div class="shot-grid">${list.map(s => `
      <div class="shot-cell" data-device="${esc(s.device)}" data-name="${esc(s.name)}"
           title="${esc(s.device)} · ${esc(s.name)}（${_fmtTs(s.ts)}，${Math.round(s.size / 1024)}KB）">
        <img loading="lazy" src="/api/screens/view?device=${encodeURIComponent(s.device)}&name=${encodeURIComponent(s.name)}" alt="">
        <div class="shot-meta">${_fmtTs(s.ts).slice(0, 11)}</div>
      </div>`).join("")}</div>` : `<div class="empty-tip">还没有截图：在流程里加「截图存档」节点跑一次</div>`;
    $$(".shot-cell", sbox).forEach(cell => cell.onclick = () => {
      const url = `/api/screens/view?device=${encodeURIComponent(cell.dataset.device)}&name=${encodeURIComponent(cell.dataset.name)}`;
      showModal(`截图 · ${cell.dataset.name}`,
        `<img src="${url}" style="max-width:100%;max-height:70vh;display:block;margin:0 auto">`);
    });
  };

  $("#hi-refresh").onclick = loadAll;
  await loadAll();
}

// ---------------------------------------------------------------- 弹窗

function showModal(title, html) {
  $("#modal-box").innerHTML = `<h3>${esc(title)}</h3>${html}
    <div style="text-align:right;margin-top:16px"><button class="btn" id="m-close">关闭</button></div>`;
  $("#modal").classList.remove("hidden");
  $("#m-close").onclick = closeModal;
  $("#modal").onclick = e => { if (e.target === $("#modal")) closeModal(); };
}
function closeModal() {
  const m = $("#modal");
  m.classList.add("modal-closing");
  setTimeout(() => { m.classList.add("hidden"); m.classList.remove("modal-closing"); }, 160);
}

// ---------------------------------------------------------------- 启动

window.addEventListener("hashchange", route);
$$(".nav-item").forEach(el => {
  el.onclick = () => {
    if (el.dataset.soon) { soon(el.dataset.soon); return; }
    location.hash = "#/" + el.dataset.route;
  };
});
$("#btn-logout").onclick = async () => {
  await api("/api/logout", { method: "POST" });
  ME = null;
  location.hash = "#/login";
  renderLogin();
};

(async function boot() {
  if (location.hash.startsWith("#/login")) { renderLogin(); return; }
  try {
    const me = await api("/api/me");
    ME = me;
    enterApp();
    route();
  } catch (e) {
    renderLogin();
  }
})();
