/* AutoShizuku 平台：流程编排画布 + 取点工具 + 工具库（移植自 clashofclans 项目） */
"use strict";

// ---------------------------------------------------------------- 元数据

const TYPE_META = {
  start:      { label: "开始",       color: "#8a8f98" },
  tap:        { label: "点击",       color: "#c9571f" },
  long_press: { label: "长按",       color: "#a8452c" },
  swipe:      { label: "滑动",       color: "#e0912f" },
  delay:      { label: "延时",       color: "#8a8f98" },
  input_text: { label: "文字输入",   color: "#5f8f6a" },
  screenshot: { label: "截图存档",   color: "#7a9e5f" },
  flow:       { label: "子流程",     color: "#2f7fbf" },
  text:       { label: "文字识别",   color: "#d9534f" },
  ai:         { label: "AI图片理解", color: "#13a8a8" },
  ai_region:  { label: "大模型理解", color: "#4a90d9" },
  ai_number:  { label: "数字判断",   color: "#1f7fb8" },
  find_tap:   { label: "找图点击",   color: "#b8860b" },
  wait_image: { label: "等待画面",   color: "#5a8fbf" },
  var:        { label: "变量",       color: "#6a5acd" },
  if_var:     { label: "条件判断",   color: "#8f4fbf" },
  stop:       { label: "终止",       color: "#c22f2f" },
  loop:       { label: "循环",       color: "#c2185b" },
  key:        { label: "按键",       color: "#7c5cd6" },
  open_app:   { label: "打开应用",   color: "#3aa76d" },
};
const DECISION_TYPES = ["text", "ai", "ai_region", "ai_number", "if_var"];

/** 节点出口手柄配置：id / 标签 / 颜色 / 纵向位置比例 */
function nodeHandles(t) {
  if (t === "loop") return [
    { id: "loop", label: "循环", color: "#e0912f", y: 0.32 },
    { id: "done", label: "完成", color: "#4a90d9", y: 0.72 },
  ];
  if (t === "find_tap") return [
    { id: "found",  label: "找到", color: "#3aa76d", y: 0.32 },
    { id: "missed", label: "未找到", color: "#d9534f", y: 0.72 },
  ];
  if (t === "wait_image") return [
    { id: "found",   label: "出现", color: "#3aa76d", y: 0.32 },
    { id: "timeout", label: "超时", color: "#d9534f", y: 0.72 },
  ];
  if (isDecision(t)) return [
    { id: "yes", label: "是", color: "#3aa76d", y: 0.32 },
    { id: "no",  label: "否", color: "#d9534f", y: 0.72 },
  ];
  return [{ id: "out", label: "", color: "#5b84c4", y: 0.5 }];
}
/** 全部节点类型的出口手柄汇总（连线颜色/标签查询用） */
const ALL_HANDLES = {};
Object.keys(TYPE_META).forEach(t => nodeHandles(t).forEach(h => { ALL_HANDLES[h.id] = h; }));
const KEY_LABELS = { back: "返回", home: "主页", recents: "最近任务", volume_up: "音量+", volume_down: "音量-" };
const NODE_W = 196;

const f2 = v => Number(v ?? 0).toFixed(2);

function typeLabel(t) { return (TYPE_META[t] || {}).label || t; }
function typeColor(t) { return (TYPE_META[t] || {}).color || "#8a8f98"; }
function isDecision(t) { return DECISION_TYPES.includes(t); }

function nodeSummary(d) {
  if (!d) return "";
  if (d.nodeType === "tap") {
    const pos = d.point ? `点位「${d.point}」` : d.area ? `区域「${d.area}」中心` : `(${f2(d.x)}, ${f2(d.y)})`;
    const rep = +d.times > 1 ? ` × ${d.times} 次` : "";
    const jit = +d.jitter > 0 ? ` ±${d.jitter}px` : "";
    return `点击·${pos}${rep}${jit}`;
  }
  if (d.nodeType === "long_press") {
    const pos = d.point ? `点位「${d.point}」` : d.area ? `区域「${d.area}」中心` : `(${f2(d.x)}, ${f2(d.y)})`;
    return `长按·${pos} · ${d.duration || 800}ms`;
  }
  if (d.nodeType === "swipe") {
    const s = d.point ? `「${d.point}」` : d.area ? `区域「${d.area}」` : `(${f2(d.x)},${f2(d.y)})`;
    const e = d.endPoint ? `「${d.endPoint}」` : d.endArea ? `区域「${d.endArea}」` : `(${f2(d.endX)},${f2(d.endY)})`;
    return `滑动 ${s} → ${e} · ${d.duration || 400}ms`;
  }
  if (d.nodeType === "delay") {
    const ms = d.ms || 0, ms2 = d.ms2 || 0;
    return ms2 > ms ? `延时 ${ms}~${ms2}ms 随机` : `延时 ${ms}ms`;
  }
  if (d.nodeType === "input_text") return `输入「${(d.text || "").slice(0, 14) || "（未填）"}」${d.submit ? "并回车" : ""}`;
  if (d.nodeType === "screenshot") return "截图存档（保存到服务器）";
  if (d.nodeType === "flow") {
    const names = (Array.isArray(d.flowNames) && d.flowNames.length ? d.flowNames : (d.flowName ? [d.flowName] : []));
    if (!names.length) return "子流程（未选择）";
    return names.length > 1
      ? `随机子流程 ${names.length} 选 1：${names.map(x => `「${x}」`).join("")}`
      : `子流程「${names[0]}」`;
  }
  if (d.nodeType === "key") return `按键 ${KEY_LABELS[d.key] || d.key || ""}`;
  if (d.nodeType === "open_app") return `打开 ${d.app || "（未填）"}`;
  if (d.nodeType === "text") return `等文字「${d.keyword || ""}」出现 · 最多 ${d.retryTimes || 15} 次`;
  if (d.nodeType === "ai") {
    const p = String(d.prompt || "").trim();
    return `AI判断·${p ? p.slice(0, 16) : "未填提示词"} · 最多 ${d.retryTimes || 1} 次`;
  }
  if (d.nodeType === "ai_region") {
    const p = String(d.prompt || "").trim();
    const exp = String(d.expected || "").trim();
    return `理解·区域「${d.area || "未选"}」·${p ? p.slice(0, 14) : "未填提示词"}${exp ? `·期望「${exp.slice(0, 8)}」` : ""}`;
  }
  if (d.nodeType === "ai_number") {
    const opw = { gte: "≥", lte: "≤", eq: "=" }[d.op] || "≥";
    return `数字判断·区域「${d.area || "未选"}」${opw}${d.target ?? "?"}`;
  }
  if (d.nodeType === "find_tap") return `找图「${d.tpl || "未选模板"}」点击 · 阈值 ${d.threshold ?? 0.8}`;
  if (d.nodeType === "wait_image") return `等画面「${d.tpl || "未选模板"}」出现 · 最多 ${d.timeoutSec ?? 30}s`;
  if (d.nodeType === "var") return `变量「${d.name || "未填"}」${d.mode === "add" ? "累加" : "设为"} ${d.value ?? 0}`;
  if (d.nodeType === "if_var") {
    const opw = { gte: "≥", lte: "≤", eq: "=", ne: "≠" }[d.op] || "≥";
    return `条件·「${d.name || "未填"}」${opw}${d.value ?? 0}`;
  }
  if (d.nodeType === "stop") return `终止流程${d.message ? `·${String(d.message).slice(0, 12)}` : ""}`;
  if (d.nodeType === "loop") return `循环 ${d.times || 3} 次（循环体末尾连回本节点）`;
  return "";
}

function defaultParams(type) {
  if (type === "tap") return { x: 0.5, y: 0.5, point: "", area: "", times: 1, intervalMs: 300, jitter: 0 };
  if (type === "long_press") return { x: 0.5, y: 0.5, point: "", area: "", duration: 800, jitter: 0 };
  if (type === "swipe") return { x: 0.5, y: 0.6, endX: 0.5, endY: 0.25, duration: 400, point: "", area: "", endPoint: "", endArea: "" };
  if (type === "delay") return { ms: 1000, ms2: 0 };
  if (type === "input_text") return { text: "", submit: false };
  if (type === "screenshot") return {};
  if (type === "flow") return { flowName: "", flowNames: [] };
  if (type === "key") return { key: "back" };
  if (type === "open_app") return { app: "" };
  if (type === "text") return { keyword: "", retryTimes: 15, intervalMs: 2000 };
  if (type === "ai") return { prompt: "", retryTimes: 1, intervalMs: 2000 };
  if (type === "ai_region") return { area: "", prompt: "", expected: "", retryTimes: 1, intervalMs: 2000 };
  if (type === "ai_number") return { area: "", prompt: "", op: "gte", target: 0, retryTimes: 1, intervalMs: 2000 };
  if (type === "find_tap") return { tpl: "", threshold: 0.8, retryTimes: 1, intervalMs: 1500, jitter: 0 };
  if (type === "wait_image") return { tpl: "", threshold: 0.8, timeoutSec: 30, intervalMs: 1500 };
  if (type === "var") return { name: "", mode: "set", value: 1 };
  if (type === "if_var") return { name: "", op: "gte", value: 1 };
  if (type === "stop") return { message: "" };
  if (type === "loop") return { times: 3 };
  return {};
}

// ---------------------------------------------------------------- 共享：设备列表 / 分辨率 / 点位缓存

let DEVICES = [];

async function loadDevicesList() {
  try { DEVICES = (await api("/api/devices")).devices; } catch (e) { DEVICES = []; }
  return DEVICES;
}

const _sizeCache = {};
async function deviceScreenSize(rowId) {
  if (_sizeCache[rowId]) return _sizeCache[rowId];
  try {
    const r = await api(`/api/devices/${rowId}/control`, { method: "POST", body: { tool: "device_info", args: {} } });
    const m = /(\d+)\s*[x×]\s*(\d+)/.exec(r.text || "");
    if (m) { _sizeCache[rowId] = [+m[1], +m[2]]; return _sizeCache[rowId]; }
  } catch (e) { /* ignore */ }
  return null;
}

const _ptsCache = {};
async function loadPointsFor(deviceId) {
  if (_ptsCache[deviceId]) return _ptsCache[deviceId];
  try {
    const r = await api(`/api/points?device=${encodeURIComponent(deviceId)}`);
    _ptsCache[deviceId] = r;
  } catch (e) { _ptsCache[deviceId] = { points: {}, areas: {}, folders: [] }; }
  return _ptsCache[deviceId];
}

function flDevLabel(d) {
  return `${d.name || d.deviceId}${d.shared ? "（共享）" : ""}${d.online ? "" : "（离线）"}`;
}

function deviceSelectHtml(id, onlineOnly) {
  const devs = onlineOnly ? DEVICES.filter(d => d.online) : DEVICES;
  if (!devs.length) return `<select id="${id}"><option value="">（尚未绑定设备）</option></select>`;
  return `<select id="${id}">${devs.map(d =>
    `<option value="${d.id}">${esc(flDevLabel(d))}</option>`).join("")}</select>`;
}

// ================================================================ 取点工具页

const PTS = {
  rowId: null, deviceId: "", points: {}, folders: [], areas: {},
  natW: 0, natH: 0, screen: null,
  pending: null,        // {kind: point|area|repick|rearea, name}
  clicks: [],           // 区域两次点击
  groupVisible: {}, showAreas: true, filter: "__all__",
  img: null,
};

async function renderPoints(view) {
  await loadDevicesList();
  view.innerHTML = `
    <div class="page-title">取点工具</div>
    <div class="page-sub">截图上取点位 / 框选区域并命名保存，供流程画布的任意节点引用插入（自己的设备、好友共享的设备都可以选）</div>
    <div class="pts-share-tip" id="p-share-tip" style="display:none"></div>
    <div class="pts-wrap">
      <div class="pts-left panel">
        <div class="pts-bar">
          ${deviceSelectHtml("p-dev")}
          <button class="btn small" id="p-shot">获取截图</button>
          <span class="pts-size" id="p-size"></span>
          <span class="pts-sep"></span>
          <button class="btn small orange" id="p-add-point">新增点位</button>
          <button class="btn small" id="p-add-area">新增区域</button>
          <button class="btn small" id="p-add-folder">新建分组</button>
          <span class="pts-sep"></span>
          <select id="p-filter"><option value="__all__">全部分组</option></select>
          <label class="pts-check"><input type="checkbox" id="p-show-areas" checked> 显示区域</label>
        </div>
        <div class="pts-hint" id="p-hint">获取截图后：点「新增点位」输入名称，再点击截图写入坐标；「新增区域」为两次点击框选。</div>
        <div class="pts-stage" id="p-stage">
          <div class="pts-empty" id="p-empty">还没有截图，点上方「获取截图」</div>
          <img id="p-img" draggable="false" style="display:none">
          <svg id="p-overlay"></svg>
          <div class="coord-badge" id="p-coord" style="display:none"></div>
        </div>
      </div>
      <div class="pts-right panel">
        <h3>点位库 <span class="pts-count" id="p-count"></span></h3>
        <div id="p-list"><div class="empty-tip">加载中…</div></div>
        <h3 style="margin-top:18px">区域库 <span class="pts-count" id="p-acount"></span></h3>
        <div id="p-areas"><div class="empty-tip">—</div></div>
      </div>
    </div>`;

  PTS.img = $("#p-img");
  PTS.rowId = DEVICES.length ? DEVICES[0].id : null;
  PTS.deviceId = DEVICES.length ? DEVICES[0].deviceId : "";
  if ($("#p-dev").value) PTS.rowId = +$("#p-dev").value;
  const selDev = DEVICES.find(d => d.id === PTS.rowId);
  if (selDev) PTS.deviceId = selDev.deviceId;

  $("#p-dev").onchange = async () => {
    PTS.rowId = +$("#p-dev").value || null;
    const d = DEVICES.find(x => x.id === PTS.rowId);
    PTS.deviceId = d ? d.deviceId : "";
    PTS.screen = null; $("#p-size").textContent = "";
    updatePtsShareTip();
    deviceScreenSize(PTS.rowId).then(s => { if (s) { PTS.screen = s; $("#p-size").textContent = `${s[0]} × ${s[1]}`; } });
    await reloadPtsData();
    renderPtsList(); drawPtsOverlay();
  };
  if (PTS.rowId) $("#p-dev").onchange();

  $("#p-shot").onclick = async () => {
    if (!PTS.rowId) { toast("请先绑定设备", true); return; }
    const btn = $("#p-shot"); btn.disabled = true; btn.textContent = "截图…";
    try {
      const resp = await fetch(`/api/devices/${PTS.rowId}/screen?q=85&w=1080`, { credentials: "same-origin" });
      if (!resp.ok) throw new Error((await resp.json().catch(() => ({}))).error || `HTTP ${resp.status}`);
      const blob = await resp.blob();
      PTS.img.src = URL.createObjectURL(blob);
      PTS.img.style.display = "block";
      $("#p-empty").style.display = "none";
    } catch (e) { toast("截图失败：" + e.message, true); }
    btn.disabled = false; btn.textContent = "获取截图";
  };
  PTS.img.onload = () => {
    PTS.natW = PTS.img.naturalWidth; PTS.natH = PTS.img.naturalHeight;
    drawPtsOverlay();
  };

  $("#p-add-point").onclick = async () => {
    if (!PTS.img.src) { toast("请先获取截图", true); return; }
    const name = (await uiPrompt("输入点位名称（如：发布按钮、确认）"));
    if (!name || !name.trim()) return;
    const n = name.trim();
    if (PTS.points[n] !== undefined) {
      if (!(await uiConfirm(`点位「${n}」已存在，覆盖重取？`))) return;
      PTS.pending = { kind: "repick", name: n };
    } else PTS.pending = { kind: "point", name: n };
    setPtsHint(`取点中：「${n}」— 点击截图上的目标位置`);
  };
  $("#p-add-area").onclick = async () => {
    if (!PTS.img.src) { toast("请先获取截图", true); return; }
    const name = (await uiPrompt("输入区域名称（如：评论区、资源栏）"));
    if (!name || !name.trim()) return;
    const n = name.trim();
    if (PTS.areas[n] !== undefined && !(await uiConfirm(`区域「${n}」已存在，覆盖重取？`))) return;
    PTS.pending = { kind: "area", name: n };
    PTS.clicks = [];
    setPtsHint(`框选中：「${n}」— 第 1 次点击左上角，第 2 次点击右下角`);
  };
  $("#p-add-folder").onclick = async () => {
    const name = (await uiPrompt("输入分组名称（如：首页按钮、我的页面）"));
    if (!name || !name.trim()) return;
    const n = name.trim();
    if (!PTS.folders.includes(n)) PTS.folders.push(n);
    await savePtsData(); renderPtsList();
  };
  $("#p-show-areas").onchange = () => { PTS.showAreas = $("#p-show-areas").checked; drawPtsOverlay(); };
  $("#p-filter").onchange = () => { PTS.filter = $("#p-filter").value; renderPtsList(); };

  // 截图点选：十字光标 + 坐标徽标
  const stage = $("#p-stage"), coord = $("#p-coord");
  stage.addEventListener("mousemove", e => {
    const p = ptsImagePoint(e);
    if (!p) { coord.style.display = "none"; return; }
    const r = stage.getBoundingClientRect();
    coord.style.display = "block";
    coord.style.left = Math.min(e.clientX - r.left + 14, r.width - 100) + "px";
    coord.style.top = Math.min(e.clientY - r.top + 14, r.height - 30) + "px";
    coord.textContent = `(${Math.round(p.x * (PTS.screen ? PTS.screen[0] : PTS.natW))}, ${Math.round(p.y * (PTS.screen ? PTS.screen[1] : PTS.natH))})`;
  });
  stage.addEventListener("mouseleave", () => { coord.style.display = "none"; });
  PTS.img.addEventListener("click", async e => {
    const p = ptsImagePoint(e);
    if (!p) return;
    if (!PTS.pending) { toast("先点「新增点位」或「新增区域」再点击截图"); return; }
    const kind = PTS.pending.kind, name = PTS.pending.name;
    if (kind === "point" || kind === "repick") {
      PTS.points[name] = { x: +p.x.toFixed(4), y: +p.y.toFixed(4) };
      PTS.pending = null; setPtsHint("");
      await savePtsData(); renderPtsList(); drawPtsOverlay();
      toast(`点位「${name}」已保存（${PTS.points[name].x}, ${PTS.points[name].y}）`);
    } else if (kind === "area" || kind === "rearea") {
      PTS.clicks.push(p);
      if (PTS.clicks.length < 2) { setPtsHint(`「${name}」已选左上角 (${p.x.toFixed(3)}, ${p.y.toFixed(3)})，请点击右下角`); return; }
      const [a, b] = PTS.clicks;
      const x = Math.min(a.x, b.x), y = Math.min(a.y, b.y);
      const w = Math.abs(b.x - a.x), h = Math.abs(b.y - a.y);
      if (w < 0.01 || h < 0.01) { PTS.clicks = []; toast("区域太小，请重新框选", true); return; }
      PTS.areas[name] = { x: +x.toFixed(4), y: +y.toFixed(4), w: +w.toFixed(4), h: +h.toFixed(4) };
      PTS.pending = null; PTS.clicks = []; setPtsHint("");
      await savePtsData(); renderPtsList(); drawPtsOverlay();
      toast(`区域「${name}」已保存`);
    }
  });

  await reloadPtsData();
  renderPtsList(); drawPtsOverlay();
  if (PTS.rowId) deviceScreenSize(PTS.rowId).then(s => { if (s) { PTS.screen = s; $("#p-size").textContent = `${s[0]} × ${s[1]}`; } });
}

function setPtsHint(t) { const el = $("#p-hint"); if (el) el.textContent = t || "获取截图后：点「新增点位」输入名称，再点击截图写入坐标；「新增区域」为两次点击框选。"; }

/** 取点工具当前选中的是好友共享设备时，顶部提示操作会落到对方手机上 */
function updatePtsShareTip() {
  const el = $("#p-share-tip");
  if (!el) return;
  const d = DEVICES.find(x => x.id === PTS.rowId);
  if (d && d.shared) {
    el.style.display = "block";
    el.innerHTML = `<b>共享设备</b> · ${esc(d.name || d.deviceId)}${d.owner ? `（所有者 ${esc(d.owner)}）` : ""}`
      + " — 这里的截图、取点后的「测试点击」都会直接作用到对方的手机屏幕上";
  } else {
    el.style.display = "none";
    el.textContent = "";
  }
}

function ptsImagePoint(e) {
  const img = PTS.img;
  if (!img.naturalWidth) return null;
  const r = img.getBoundingClientRect();
  const scale = Math.min(r.width / img.naturalWidth, r.height / img.naturalHeight);
  const drawW = img.naturalWidth * scale, drawH = img.naturalHeight * scale;
  const offX = r.left + (r.width - drawW) / 2, offY = r.top + (r.height - drawH) / 2;
  const x = (e.clientX - offX) / drawW, y = (e.clientY - offY) / drawH;
  if (x < 0 || x > 1 || y < 0 || y > 1) return null;
  return { x, y };
}

async function reloadPtsData() {
  if (!PTS.deviceId) { PTS.points = {}; PTS.folders = []; PTS.areas = {}; return; }
  const r = await loadPointsFor(PTS.deviceId);
  PTS.points = JSON.parse(JSON.stringify(r.points || {}));
  PTS.folders = [...(r.folders || [])];
  PTS.areas = JSON.parse(JSON.stringify(r.areas || {}));
  // 分组筛选下拉
  const sel = $("#p-filter");
  if (sel) {
    const cur = sel.value || "__all__";
    sel.innerHTML = `<option value="__all__">全部分组</option><option value="">未分类</option>` +
      PTS.folders.map(f => `<option value="${esc(f)}">${esc(f)}</option>`).join("");
    sel.value = [...sel.options].some(o => o.value === cur) ? cur : "__all__";
  }
}

async function savePtsData() {
  if (!PTS.deviceId) return;
  delete _ptsCache[PTS.deviceId];
  try {
    await api("/api/points/save", { method: "POST",
      body: { device: PTS.deviceId, points: PTS.points, folders: PTS.folders, areas: PTS.areas } });
  } catch (e) { toast("保存失败：" + e.message, true); }
}

function drawPtsOverlay() {
  const svg = $("#p-overlay");
  if (!svg || !PTS.natW) return;
  svg.setAttribute("viewBox", `0 0 ${PTS.natW} ${PTS.natH}`);
  svg.style.display = "block";
  let html = "";
  if (PTS.showAreas) {
    for (const [name, a] of Object.entries(PTS.areas)) {
      html += `<g class="ov-area"><rect x="${a.x * PTS.natW}" y="${a.y * PTS.natH}" width="${a.w * PTS.natW}" height="${a.h * PTS.natH}" />
        <text x="${a.x * PTS.natW + 4}" y="${a.y * PTS.natH + 16}">${esc(name)}</text></g>`;
    }
  }
  // 点位标记：只显示当前筛选可见分组
  for (const [name, p] of Object.entries(PTS.points)) {
    if (!isPtsGroupVisible(p.folder || "")) continue;
    html += `<g class="ov-point"><circle cx="${p.x * PTS.natW}" cy="${p.y * PTS.natH}" r="7" />
      <circle cx="${p.x * PTS.natW}" cy="${p.y * PTS.natH}" r="2.2" />
      <text x="${p.x * PTS.natW + 10}" y="${p.y * PTS.natH - 8}">${esc(name)}</text></g>`;
  }
  svg.innerHTML = html;
}

function isPtsGroupVisible(folder) {
  if (PTS.filter === "__all__") return true;
  return (folder || "") === PTS.filter;
}

function renderPtsList() {
  const box = $("#p-list"), abox = $("#p-areas");
  if (!box) return;
  $("#p-count").textContent = Object.keys(PTS.points).length ? `共 ${Object.keys(PTS.points).length} 个` : "";
  $("#p-acount").textContent = Object.keys(PTS.areas).length ? `共 ${Object.keys(PTS.areas).length} 个` : "";

  // 分组渲染
  const byFolder = {};
  for (const [name, p] of Object.entries(PTS.points)) {
    const f = p.folder || "";
    (byFolder[f] = byFolder[f] || []).push({ name, ...p });
  }
  const groups = [];
  if (byFolder[""]) groups.push({ key: "", label: "未分类", pts: byFolder[""] });
  for (const f of PTS.folders) if (byFolder[f]) groups.push({ key: f, label: f, pts: byFolder[f] });
  for (const f of Object.keys(byFolder)) if (f && !PTS.folders.includes(f)) groups.push({ key: f, label: f, pts: byFolder[f], orphan: true });

  const visible = PTS.filter === "__all__" ? groups : groups.filter(g => g.key === PTS.filter);
  const row = (pt) => `
    <div class="pts-row" data-name="${esc(pt.name)}">
      <div class="pts-row-main">
        <b>${esc(pt.name)}</b>
        <span class="pts-xy">(${pt.x}, ${pt.y})${pt.folder && pt.folder !== PTS.filter && PTS.filter !== "__all__" ? "" : ""}</span>
      </div>
      <div class="pts-row-btns">
        <button class="btn tiny" data-test="${esc(pt.name)}">测试</button>
        <button class="btn tiny" data-repick="${esc(pt.name)}">重取</button>
        <button class="btn tiny danger" data-del="${esc(pt.name)}">删除</button>
      </div>
    </div>`;
  box.innerHTML = visible.length ? visible.map(g => `
    <div class="pts-group">
      <div class="pts-group-head">
        <span>${esc(g.label)} <i>${g.pts.length}</i></span>
        ${g.key ? `<button class="btn tiny danger" data-delfolder="${esc(g.key)}">删分组</button>` : ""}
      </div>
      ${g.pts.map(row).join("") || `<div class="empty-tip">（空）</div>`}
    </div>`).join("") : `<div class="empty-tip">还没有点位：先获取截图，再点「新增点位」</div>`;

  abox.innerHTML = Object.keys(PTS.areas).length ? Object.entries(PTS.areas).map(([name, a]) => `
    <div class="pts-row">
      <div class="pts-row-main"><b>${esc(name)}</b>
        <span class="pts-xy">(${a.x}, ${a.y}) ${a.w} × ${a.h}</span></div>
      <div class="pts-row-btns">
        <button class="btn tiny" data-rearea="${esc(name)}">重取</button>
        <button class="btn tiny danger" data-delarea="${esc(name)}">删除</button>
      </div>
    </div>`).join("") : `<div class="empty-tip">还没有区域：点「新增区域」两次点击框选</div>`;

  $$("#p-list [data-test]").forEach(b => b.onclick = async () => {
    const name = b.dataset.test, p = PTS.points[name];
    if (!PTS.screen) PTS.screen = await deviceScreenSize(PTS.rowId);
    if (!PTS.screen) { toast("无法获取屏幕分辨率", true); return; }
    try {
      await control(PTS.rowId, "tap", { x: Math.round(p.x * PTS.screen[0]), y: Math.round(p.y * PTS.screen[1]) });
      toast(`已在手机上点击「${name}」(${Math.round(p.x * PTS.screen[0])}, ${Math.round(p.y * PTS.screen[1])})`);
    } catch (e) { toast(e.message, true); }
  });
  $$("#p-list [data-repick]").forEach(b => b.onclick = () => {
    PTS.pending = { kind: "repick", name: b.dataset.repick };
    setPtsHint(`重取「${b.dataset.repick}」— 点击截图上的新位置`);
  });
  $$("#p-list [data-del]").forEach(b => b.onclick = async () => {
    if (!(await uiConfirm(`删除点位「${b.dataset.del}」？引用它的流程节点将读不到它`))) return;
    delete PTS.points[b.dataset.del];
    await savePtsData(); renderPtsList(); drawPtsOverlay();
  });
  $$("#p-list [data-delfolder]").forEach(b => b.onclick = async () => {
    const f = b.dataset.delfolder;
    if (!(await uiConfirm(`删除分组「${f}」？（组内点位自动归入未分类）`))) return;
    PTS.folders = PTS.folders.filter(x => x !== f);
    for (const p of Object.values(PTS.points)) if (p.folder === f) delete p.folder;
    await savePtsData(); reloadPtsData().then(() => { renderPtsList(); drawPtsOverlay(); });
  });
  $$("#p-areas [data-rearea]").forEach(b => b.onclick = () => {
    PTS.pending = { kind: "rearea", name: b.dataset.rearea };
    PTS.clicks = [];
    setPtsHint(`重取区域「${b.dataset.rearea}」— 两次点击框选`);
  });
  $$("#p-areas [data-delarea]").forEach(b => b.onclick = async () => {
    if (!(await uiConfirm(`删除区域「${b.dataset.delarea}」？`))) return;
    delete PTS.areas[b.dataset.delarea];
    await savePtsData(); renderPtsList(); drawPtsOverlay();
  });
}

// ================================================================ 流程编排页（画布）

const FL = {
  list: [], curId: null, name: "", loops: 1, nodes: [], edges: [],
  seq: 1, edgeSeq: 0, sel: new Set(), dirty: false,
  zoom: 1, pan: { x: 40, y: 40 },
  devices: [], runDevRow: null,
  pendingConn: null, dragging: null, panning: null,
  undo: [], redo: [], savedSnap: "", historyMax: 100,
};

function flowV2() {
  return {
    version: 2, loops: FL.loops,
    nodes: FL.nodes.map(n => {
      const { id, nodeType, position, ...params } = n;
      const out = { id, type: nodeType, ...params };
      if ("name" in out && !String(out.name || "").trim()) delete out.name;
      Object.keys(out).forEach(k => { if (k.startsWith("_")) delete out[k]; });
      out.position = { x: Math.round(position.x), y: Math.round(position.y) };
      return out;
    }),
    edges: FL.edges.map(e => ({ source: e.source, target: e.target, sourceHandle: e.sourceHandle || "out" })),
  };
}

function loadV2(flow) {
  FL.nodes = []; FL.edges = []; FL.sel = new Set();
  FL.loops = Math.max(1, Math.round(Number(flow?.loops) || 1));
  let maxSeq = 0;
  for (const n of (flow?.nodes || [])) {
    const m = /^n(\d+)$/.exec(String(n.id));
    if (m) maxSeq = Math.max(maxSeq, +m[1]);
    const { id, type, position, ...params } = n || {};
    FL.nodes.push({ id: String(id), nodeType: type, position: { x: position?.x || 0, y: position?.y || 0 }, ...params });
  }
  FL.seq = maxSeq + 1;
  const byId = new Set(FL.nodes.map(n => n.id));
  const seen = new Map();
  (flow?.edges || []).forEach((e, i) => {
    if (!e?.source || !e?.target || !byId.has(String(e.source)) || !byId.has(String(e.target))) return;
    seen.set(`${e.source}::${e.sourceHandle || "out"}`, { ...e, _seq: i });
  });
  FL.edges = [...seen.values()].sort((a, b) => a._seq - b._seq)
    .map(e => ({ source: String(e.source), target: String(e.target), sourceHandle: e.sourceHandle || "out" }));
}

async function renderFlows(view) {
  await loadDevicesList();
  // 预加载所有设备的点位/区域/模板图库，供节点编辑器引用下拉使用
  FL._refData = { points: {}, areas: {}, tpls: {} };
  await Promise.all(DEVICES.map(async d => {
    const r = await loadPointsFor(d.deviceId);
    Object.assign(FL._refData.points, r.points || {});
    Object.assign(FL._refData.areas, r.areas || {});
    try {
      const t = await api(`/api/templates?device=${encodeURIComponent(d.deviceId)}`);
      (t.templates || []).forEach(x => { FL._refData.tpls[x.name] = x; });
    } catch (e) { /* ignore */ }
  }));
  view.innerHTML = `
    <div class="page-title">流程编排</div>
    <div class="page-sub">录制完成后在画布里编排：插入取点工具的点位/区域，手动填坐标滑动，节点组合可存进工具库随时调用；好友共享的设备也可直接选中运行、截图取点</div>
    <div class="fl-wrap">
      <aside class="fl-list panel">
        <button class="btn orange" id="fl-new" style="width:100%">＋ 新建流程</button>
        <div id="fl-items"></div>
      </aside>
      <div class="fl-main">
        <div class="fl-toolbar panel" id="fl-toolbar"></div>
        <div class="fl-viewport" id="fl-viewport"><div class="fl-stage" id="fl-stage"><svg id="fl-edges"></svg></div></div>
        <div class="fl-tip">单击节点编辑参数 · 拖动圆点连线 · 拖空白处平移 · 滚轮缩放 · 选中后 Delete 删除 · Shift+点选多选 · Ctrl+Z 撤销 · Ctrl+Shift+Z 重做</div>
      </div>
    </div>
    <div id="fl-modal-mask" class="modal-mask hidden"><div class="modal fl-modal" id="fl-modal"></div></div>`;

  $("#fl-new").onclick = async () => {
    const name = (await uiPrompt("流程名称："));
    if (!name || !name.trim()) return;
    try {
      const r = await api("/api/flows", { method: "POST",
        body: { name: name.trim(), flow: { version: 2, loops: 1,
          nodes: [{ id: "start", type: "start", position: { x: 0, y: 200 } }], edges: [] } } });
      toast("已创建");
      await loadFlowList();
      openFlowById(r.id);
    } catch (e) { toast(e.message, true); }
  };

  await loadFlowList();
  renderToolbar();
  bindCanvas();
  // 从脚本市场下载后：自动打开刚生成到自己流程里的那个流程
  const openId = window.__openFlowId;
  window.__openFlowId = 0;
  if (openId && FL.list.some(f => f.id === openId)) await openFlowById(openId);
  else if (FL.list.length) openFlowById(FL.list[0].id);
  else renderEditorEmpty();
}

async function loadFlowList() {
  try { FL.list = (await api("/api/flows")).flows; } catch (e) { FL.list = []; }
  const box = $("#fl-items");
  if (!FL.list.length) { box.innerHTML = `<div class="empty-tip">还没有流程</div>`; return; }
  box.innerHTML = FL.list.map(f => `
    <div class="fl-item ${f.id === FL.curId ? "active" : ""}" data-id="${f.id}">
      <div class="fl-item-name">${esc(f.name)}</div>
      <div class="fl-item-btns">
        <button class="btn tiny orange" data-run="${f.id}">运行</button>
        <button class="btn tiny danger" data-del="${f.id}">删</button>
      </div>
    </div>`).join("");
  $$("#fl-items .fl-item").forEach(el => el.onclick = e => {
    if (e.target.dataset.run || e.target.dataset.del) return;
    openFlowById(+el.dataset.id);
  });
  $$("#fl-items [data-del]").forEach(b => b.onclick = async () => {
    if (!(await uiConfirm("删除该流程？"))) return;
    await api(`/api/flows/${b.dataset.del}`, { method: "DELETE" });
    if (FL.curId === +b.dataset.del) {
      FL.curId = null; FL.nodes = []; FL.edges = [];
      FL.undo = []; FL.redo = []; FL.savedSnap = "";
      renderEditorEmpty();
    }
    await loadFlowList();
  });
  $$("#fl-items [data-run]").forEach(b => b.onclick = () => runFlowById(+b.dataset.run));
}

async function openFlowById(id) {
  const f = FL.list.find(x => x.id === id);
  if (!f) return;
  FL.curId = f.id; FL.name = f.name;
  loadV2(f.flow || {});
  FL.dirty = false;
  FL.undo = []; FL.redo = []; FL.savedSnap = flowSnapshot();
  FL.runDevRow = DEVICES.find(d => d.online)?.id || DEVICES[0]?.id || null;
  renderToolbar(); renderCanvas(); renderFlowListActive();
}

function renderFlowListActive() {
  $$("#fl-items .fl-item").forEach(el => el.classList.toggle("active", +el.dataset.id === FL.curId));
}

// ---- 工具条 ----
const ADD_MENU = ["start", "tap", "long_press", "swipe", "delay", "input_text", "screenshot", "flow", "text", "ai", "ai_region", "ai_number", "find_tap", "wait_image", "var", "if_var", "loop", "key", "open_app", "stop"];

function renderToolbar() {
  const tb = $("#fl-toolbar");
  if (!tb) return;
  if (!FL.curId) { tb.innerHTML = `<span class="muted">← 从左侧选择或新建一个流程开始编排</span>`; return; }
  tb.innerHTML = `
    <span class="fl-tb-label">添加节点</span>
    ${ADD_MENU.map(t => `<button class="btn tiny" data-add="${t}" ${t === "start" && FL.nodes.some(n => n.nodeType === "start") ? "disabled" : ""}>＋${typeLabel(t)}</button>`).join("")}
    <span class="pts-sep"></span>
    <button class="btn tiny" id="fl-save-tool">存为工具</button>
    <button class="btn tiny" id="fl-tools">工具库</button>
    <button class="btn tiny" id="fl-pub" title="把当前画布流程开源到脚本市场，供其他用户下载到自己的流程">开源到市场</button>
    <span class="pts-sep"></span>
    <button class="btn tiny ai" id="fl-ai-open" title="AI 编排助手：用对话描述步骤，自动添加节点并连线">AI 编排</button>
    <span class="pts-sep"></span>
    <span class="fl-tb-label">整图循环</span>
    <input type="number" id="fl-loops" min="1" max="999" value="${FL.loops}" style="width:56px"> 次
    <span class="pts-sep"></span>
    ${deviceSelectHtml("fl-run-dev")}
    <button class="btn tiny orange" id="fl-run">▶ 运行</button>
    <span class="pts-sep"></span>
    <button class="btn tiny" id="fl-undo" title="${FL.undo.length ? `撤销：${esc(FL.undo[FL.undo.length - 1].label)}（Ctrl+Z）` : "撤销（Ctrl+Z）"}" ${FL.undo.length ? "" : "disabled"}>↶ 撤销</button>
    <button class="btn tiny" id="fl-redo" title="${FL.redo.length ? `重做：${esc(FL.redo[FL.redo.length - 1].label)}（Ctrl+Shift+Z）` : "重做（Ctrl+Shift+Z / Ctrl+Y）"}" ${FL.redo.length ? "" : "disabled"}>↷ 重做</button>
    <button class="btn tiny" id="fl-autolayout" title="按连线关系自动整理节点位置（可撤销）">自动排版</button>
    <button class="btn tiny" id="fl-fit">适配视图</button>
    <button class="btn tiny ${FL.dirty ? "orange" : ""}" id="fl-save">保存${FL.dirty ? " ●" : ""}</button>
    <span class="fl-cur-name">${esc(FL.name)}</span>`;

  $$("[data-add]", tb).forEach(b => b.onclick = () => addNode(b.dataset.add));
  $("#fl-loops").onchange = () => {
    const before = flowSnapshot();
    FL.loops = Math.max(1, Math.round(+$("#fl-loops").value || 1));
    commitHistory(before, "修改循环次数");
    markDirty();
  };
  $("#fl-save").onclick = saveFlow;
  $("#fl-undo").onclick = undoFlow;
  $("#fl-redo").onclick = redoFlow;
  $("#fl-autolayout").onclick = autoLayoutFlow;
  $("#fl-fit").onclick = fitView;
  updateHistoryButtons();
  $("#fl-save-tool").onclick = saveSelectionAsTool;
  $("#fl-tools").onclick = openToolLibrary;
  $("#fl-pub").onclick = () => {
    if (typeof openMarketPublishDialog !== "function") { toast("脚本市场未加载", true); return; }
    if (!FL.nodes.some(n => n.nodeType === "start")) { toast("流程缺少「开始」节点", true); return; }
    openMarketPublishDialog({ kind: "flow", defaultTitle: FL.name || "未命名流程", payload: flowV2() });
  };
  $("#fl-run").onclick = () => runFlowById(FL.curId);
  $("#fl-ai-open").onclick = openAiChat;
  if (FL.runDevRow) $("#fl-run-dev").value = FL.runDevRow;
  $("#fl-run-dev").onchange = () => { FL.runDevRow = +$("#fl-run-dev").value || null; };
}

function markDirty() {
  FL.dirty = true;
  const b = $("#fl-save");
  if (b) { b.classList.add("orange"); b.textContent = "保存 ●"; }
}

// ---- 撤销 / 重做（画布级历史：节点位置、增删、连线、参数、循环次数、自动排版、AI 编排） ----
function flowSnapshot() {
  try { return JSON.stringify(flowV2()); } catch (e) { return ""; }
}

function updateHistoryButtons() {
  const u = $("#fl-undo"), r = $("#fl-redo");
  if (u) {
    u.disabled = !FL.undo.length;
    u.title = FL.undo.length ? `撤销：${FL.undo[FL.undo.length - 1].label}（Ctrl+Z）` : "撤销（Ctrl+Z）";
  }
  if (r) {
    r.disabled = !FL.redo.length;
    r.title = FL.redo.length ? `重做：${FL.redo[FL.redo.length - 1].label}（Ctrl+Shift+Z）` : "重做（Ctrl+Shift+Z / Ctrl+Y）";
  }
}

/** 把已经改动前的快照压入撤销栈（改动后调用；与当前无差异则忽略） */
function commitHistory(beforeSnap, label) {
  if (!FL.curId || beforeSnap == null) return false;
  if (beforeSnap === flowSnapshot()) return false;
  FL.undo.push({ snap: beforeSnap, label: label || "操作" });
  if (FL.undo.length > FL.historyMax) FL.undo.shift();
  FL.redo = [];
  updateHistoryButtons();
  return true;
}

function applyFlowSnapshot(snap) {
  loadV2(JSON.parse(snap));
  FL.sel = new Set([...FL.sel].filter(id => FL.nodes.some(n => n.id === id)));
  FL.dirty = flowSnapshot() !== FL.savedSnap;
  renderToolbar();
  renderCanvas();
  updateSelection();
}

function undoFlow() {
  if (!FL.curId || !FL.undo.length) return false;
  const item = FL.undo.pop();
  FL.redo.push({ snap: flowSnapshot(), label: item.label });
  applyFlowSnapshot(item.snap);
  toast(`已撤销：${item.label}`);
  return true;
}

function redoFlow() {
  if (!FL.curId || !FL.redo.length) return false;
  const item = FL.redo.pop();
  FL.undo.push({ snap: flowSnapshot(), label: item.label });
  applyFlowSnapshot(item.snap);
  toast(`已重做：${item.label}`);
  return true;
}

async function saveFlow() {
  if (!FL.curId) return;
  if (!FL.nodes.some(n => n.nodeType === "start")) { toast("流程缺少「开始」节点", true); return; }
  const errs = validateFlow();
  if (errs) { toast(errs, true); return; }
  try {
    await api("/api/flows", { method: "POST", body: { id: FL.curId, name: FL.name, flow: flowV2() } });
    FL.dirty = false;
    FL.savedSnap = flowSnapshot();
    toast("流程已保存");
    await loadFlowList();
    renderToolbar();
  } catch (e) { toast(e.message, true); }
}

function validateFlow() {
  for (const n of FL.nodes) {
    const label = (n.name && String(n.name).trim()) || typeLabel(n.nodeType);
    if (n.nodeType === "text" && !String(n.keyword || "").trim()) return `节点「${label}」未填写等待文字`;
    if (n.nodeType === "ai" && !String(n.prompt || "").trim()) return `节点「${label}」未填写 AI 提示词`;
    if (n.nodeType === "ai_region" && !String(n.area || "").trim()) return `节点「${label}」未选择识别区域（先到取点工具框选）`;
    if (n.nodeType === "ai_region" && !String(n.prompt || "").trim()) return `节点「${label}」未填写提示词`;
    if (n.nodeType === "ai_number" && !String(n.area || "").trim()) return `节点「${label}」未选择识别区域（先到取点工具框选）`;
    if (n.nodeType === "ai_number" && !(+n.target > 0) && n.op !== "lte") return `节点「${label}」目标数值无效`;
    if (n.nodeType === "find_tap" && !String(n.tpl || "").trim()) return `节点「${label}」未选择模板图（点开节点截取）`;
    if (n.nodeType === "wait_image" && !String(n.tpl || "").trim()) return `节点「${label}」未选择模板图（点开节点截取）`;
    if (n.nodeType === "var" && !String(n.name || "").trim()) return `节点「${label}」未填写变量名`;
    if (n.nodeType === "if_var" && !String(n.name || "").trim()) return `节点「${label}」未填写变量名`;
    if (n.nodeType === "loop" && (!(+n.times > 0))) return `节点「${label}」循环次数无效`;
    if (n.nodeType === "open_app" && !String(n.app || "").trim()) return `节点「${label}」未填写应用名`;
    if (n.nodeType === "input_text" && !String(n.text || "").trim()) return `节点「${label}」未填写要输入的文字`;
    if (n.nodeType === "flow" && !(Array.isArray(n.flowNames) && n.flowNames.length) && !String(n.flowName || "").trim()) return `节点「${label}」未选择要调用的流程`;
  }
  return null;
}

async function runFlowById(id) {
  const row = FL.runDevRow || (+$("#fl-run-dev")?.value ?? null);
  if (!row) { toast("请先绑定并选择设备", true); return; }
  try {
    showModal("流程运行中…", `<pre class="fl-runlog" id="run-log">正在执行…</pre>`);
    const r = await api(`/api/flows/${id}/run`, { method: "POST", body: { deviceId: row }, timeout: 600000 });
    const box = $("#run-log");
    if (box) box.textContent = (r.log || []).join("\n") + `\n\n${r.success ? "✅ 执行成功" : "❌ 执行失败"}`;
    const mask = $("#modal");
    if (mask) mask.querySelector("h3").textContent = r.success ? "流程运行结果" : "流程运行失败";
  } catch (e) { closeModal(); toast(e.message, true); }
}

// ---- 画布渲染 ----
function renderEditorEmpty() {
  const stage = $("#fl-stage");
  if (stage) stage.innerHTML = `<svg id="fl-edges"></svg>`;
  const vp = $("#fl-viewport");
  if (vp && !vp.querySelector(".fl-empty-hint")) {
    const hint = document.createElement("div");
    hint.className = "fl-empty-hint";
    hint.textContent = "选择或新建流程后，这里会出现编排画布";
    vp.appendChild(hint);
  }
  renderToolbar();
}

function renderCanvas() {
  const vp = $("#fl-viewport");
  const oldHint = vp && vp.querySelector(".fl-empty-hint");
  if (oldHint) oldHint.remove();
  const stage = $("#fl-stage");
  stage.innerHTML = `<svg id="fl-edges"></svg>`;
  for (const n of FL.nodes) stage.appendChild(buildNodeEl(n));
  applyTransform();
  redrawEdges();
}

function buildNodeEl(n) {
  const el = document.createElement("div");
  el.className = "fl-node" + (isDecision(n.nodeType) ? " decision" : "");
  el.id = `fl-node-${n.id}`;
  el.dataset.id = n.id;
  el.style.left = n.position.x + "px";
  el.style.top = n.position.y + "px";
  const title = (n.name && String(n.name).trim()) || nodeSummary(n) || typeLabel(n.nodeType);
  const sub = (n.name && String(n.name).trim()) ? nodeSummary(n) : "";
  el.innerHTML = `
    <span class="fl-node-bar" style="background:${typeColor(n.nodeType)}"></span>
    <div class="fl-node-main">
      <div class="fl-node-head">
        <span class="fl-node-type" style="color:${typeColor(n.nodeType)}">${typeLabel(n.nodeType)}</span>
        <button class="fl-node-del" title="删除节点">×</button>
      </div>
      <div class="fl-node-title" title="${esc(title)}">${esc(title)}</div>
      ${sub ? `<div class="fl-node-sub" title="${esc(sub)}">${esc(sub)}</div>` : ""}
    </div>
    <span class="fl-handle in" data-handle="in"></span>
    ${nodeHandles(n.nodeType).map(h =>
      `<span class="fl-handle out ${h.id}" data-handle="${h.id}" title="${h.label || ""}"></span>`).join("")}`;
  return el;
}

function handlePos(nodeId, handle) {
  const el = $(`#fl-node-${nodeId}`);
  const n = FL.nodes.find(x => x.id === nodeId);
  if (!el || !n) return null;
  const h = el.offsetHeight || 58;
  if (handle === "in") return { x: n.position.x, y: n.position.y + h / 2 };
  const conf = nodeHandles(n.nodeType).find(x => x.id === handle) || { y: 0.5 };
  return { x: n.position.x + NODE_W, y: n.position.y + h * conf.y };
}

function redrawEdges(tempLine) {
  const svg = $("#fl-edges");
  if (!svg) return;
  let html = "";
  const colorOf = h => (ALL_HANDLES[h] || { color: "#5b84c4" }).color;
  const labelOf = h => (ALL_HANDLES[h] || { label: "" }).label;
  for (const e of FL.edges) {
    const a = handlePos(e.source, e.sourceHandle || "out");
    const b = handlePos(e.target, "in");
    if (!a || !b) continue;
    const c = colorOf(e.sourceHandle || "out");
    html += `<g class="fl-edge" data-e="${e.source}::${e.sourceHandle || "out"}">
      <path d="M${a.x},${a.y} C${a.x + 70},${a.y} ${b.x - 70},${b.y} ${b.x},${b.y}" stroke="${c}" class="edge-line"/>
      <path d="M${a.x},${a.y} C${a.x + 70},${a.y} ${b.x - 70},${b.y} ${b.x},${b.y}" stroke="transparent" class="edge-hit" data-del-edge="1"/>
    </g>`;
    const lbl = labelOf(e.sourceHandle || "out");
    if (lbl) {
      const mx = (a.x + b.x) / 2, my = (a.y + b.y) / 2 - 10;
      const w = lbl.length > 1 ? 36 : 26;
      html += `<g class="fl-edge-label" data-del-edge="1" data-e="${e.source}::${e.sourceHandle}"><rect x="${mx - w / 2}" y="${my - 10}" width="${w}" height="18" rx="9"/>
        <text x="${mx}" y="${my + 3}">${lbl}</text></g>`;
    }
  }
  if (tempLine) html += tempLine;
  svg.innerHTML = html;
  // 点击连线/标签删除
  $$("#fl-edges [data-del-edge]").forEach(el => el.addEventListener("click", ev => {
    ev.stopPropagation();
    const g = ev.target.closest("[data-e]");
    if (!g || !g.dataset.e) return;
    const [src, handle] = g.dataset.e.split("::");
    const before = flowSnapshot();
    FL.edges = FL.edges.filter(e => !(e.source === src && (e.sourceHandle || "out") === handle));
    commitHistory(before, "删除连线");
    markDirty(); redrawEdges();
  }));
}

// ---- 画布交互 ----
function applyTransform() {
  const stage = $("#fl-stage");
  if (stage) stage.style.transform = `translate(${FL.pan.x}px, ${FL.pan.y}px) scale(${FL.zoom})`;
}

function screenToStage(cx, cy) {
  const r = $("#fl-viewport").getBoundingClientRect();
  return { x: (cx - r.left - FL.pan.x) / FL.zoom, y: (cy - r.top - FL.pan.y) / FL.zoom };
}

function fitView() {
  if (!FL.nodes.length) { FL.pan = { x: 40, y: 40 }; FL.zoom = 1; applyTransform(); return; }
  const vp = $("#fl-viewport").getBoundingClientRect();
  const minX = Math.min(...FL.nodes.map(n => n.position.x)) - 40;
  const minY = Math.min(...FL.nodes.map(n => n.position.y)) - 40;
  const maxX = Math.max(...FL.nodes.map(n => n.position.x + NODE_W)) + 60;
  const maxY = Math.max(...FL.nodes.map(n => n.position.y + 80)) + 60;
  FL.zoom = Math.min(1.3, Math.max(0.35, Math.min(vp.width / (maxX - minX), vp.height / (maxY - minY))));
  FL.pan = { x: -minX * FL.zoom + 20, y: -minY * FL.zoom + 20 };
  applyTransform();
}

/** 自动排版：按连线关系分层（左→右），分支按出口顺序排布，回边/环不参与分层；可撤销 */
function autoLayoutFlow() {
  if (!FL.curId || !FL.nodes.length) { toast("当前没有可排版的流程", true); return; }
  if ($("#fl-modal-mask")?.classList.contains("hidden") === false) return;
  const before = flowSnapshot();
  const nodes = FL.nodes;
  const byId = new Map(nodes.map(n => [n.id, n]));
  const orderIndex = new Map(nodes.map((n, i) => [n.id, i]));
  const out = new Map(nodes.map(n => [n.id, []]));
  const undirected = new Map(nodes.map(n => [n.id, []]));
  for (const e of FL.edges) {
    if (!e || !byId.has(e.source) || !byId.has(e.target) || e.source === e.target) continue;
    out.get(e.source).push(e);
    undirected.get(e.source).push(e.target);
    undirected.get(e.target).push(e.source);
  }
  // 同一节点的多个出口按手柄定义顺序（如「是」在「否」上方），同手柄内保持原连接顺序
  for (const n of nodes) {
    const hs = nodeHandles(n.nodeType).map(h => h.id);
    out.get(n.id).sort((a, b) => {
      const ia = hs.indexOf(a.sourceHandle || "out"), ib = hs.indexOf(b.sourceHandle || "out");
      return (ia < 0 ? 99 : ia) - (ib < 0 ? 99 : ib) || orderIndex.get(a.target) - orderIndex.get(b.target);
    });
  }
  // 弱连通分量（没有连线的孤点各自成组）
  const compId = new Map();
  const comps = [];
  for (const n of nodes) {
    if (compId.has(n.id)) continue;
    const cid = comps.length, list = [];
    const stack = [n.id];
    compId.set(n.id, cid);
    while (stack.length) {
      const u = stack.pop();
      list.push(u);
      for (const v of undirected.get(u)) if (!compId.has(v)) { compId.set(v, cid); stack.push(v); }
    }
    comps.push(list);
  }
  const startNode = nodes.find(n => n.nodeType === "start");
  const compOrder = comps.map((list, cid) => ({
    list, cid,
    main: startNode ? list.includes(startNode.id) : false,
    minIdx: Math.min(...list.map(id => orderIndex.get(id))),
    minY: Math.min(...list.map(id => byId.get(id).position.y)),
    minX: Math.min(...list.map(id => byId.get(id).position.x)),
  })).sort((a, b) => (b.main - a.main) || (a.minY - b.minY) || (a.minX - b.minX) || (a.minIdx - b.minIdx));

  const H_GAP = 84, V_GAP = 40, BAND_GAP = 120;
  const heightOf = id => {
    const el = document.getElementById(`fl-node-${id}`);
    return (el && el.offsetHeight) || 78;
  };
  let curBandY = 0;
  for (const comp of compOrder) {
    const ids = comp.list;
    const idSet = new Set(ids);
    // DFS 标记回边（环）：避免循环体把层级无限拉长
    const color = new Map();
    const back = new Set();
    const dfs = u => {
      color.set(u, 1);
      for (const e of out.get(u)) {
        if (!idSet.has(e.target)) continue;
        const c = color.get(e.target) || 0;
        if (c === 0) dfs(e.target);
        else if (c === 1) back.add(e);
      }
      color.set(u, 2);
    };
    const dfsRoots = [];
    if (startNode && idSet.has(startNode.id)) dfsRoots.push(startNode.id);
    ids.filter(id => id !== startNode?.id).sort((a, b) => orderIndex.get(a) - orderIndex.get(b)).forEach(id => dfsRoots.push(id));
    for (const id of dfsRoots) if (!color.get(id)) dfs(id);
    // 去掉回边后做拓扑最长路径分层
    const indeg = new Map(ids.map(id => [id, 0]));
    const dagOut = new Map(ids.map(id => [id, []]));
    const incoming = new Map(ids.map(id => [id, []]));
    for (const u of ids) {
      for (const e of out.get(u)) {
        if (!idSet.has(e.target) || back.has(e)) continue;
        dagOut.get(u).push(e);
        incoming.get(e.target).push({ u, h: e.sourceHandle || "out" });
        indeg.set(e.target, indeg.get(e.target) + 1);
      }
    }
    const rank = new Map(ids.map(id => [id, 0]));
    const queue = ids.filter(id => indeg.get(id) === 0).sort((a, b) => orderIndex.get(a) - orderIndex.get(b));
    let qi = 0;
    while (qi < queue.length) {
      const u = queue[qi++];
      for (const e of dagOut.get(u)) {
        const v = e.target;
        const nr = rank.get(u) + 1;
        if (nr > rank.get(v)) rank.set(v, nr);
        indeg.set(v, indeg.get(v) - 1);
        if (indeg.get(v) === 0) queue.push(v);
      }
    }
    // 未入队节点（极端环结构）兜底放到当前所在层
    for (const id of ids) if (indeg.get(id) > 0) rank.set(id, rank.get(id) || 0);
    const rawLayers = [];
    for (const id of ids) {
      const r = rank.get(id) || 0;
      (rawLayers[r] = rawLayers[r] || []).push(id);
    }
    const layers = rawLayers.filter(layer => layer && layer.length);
    if (!layers.length) continue;
    // 层内按前驱重心排序，减少连线交叉（两遍）
    for (let pass = 0; pass < 2; pass++) {
      const pos = new Map();
      layers.forEach(layer => layer.forEach((id, idx) => pos.set(id, idx)));
      for (let r = 1; r < layers.length; r++) {
        const layer = layers[r];
        const score = new Map();
        layer.forEach((id, idx) => {
          const preds = incoming.get(id) || [];
          if (!preds.length) { score.set(id, idx); return; }
          const avg = preds.reduce((s, p) => s + (pos.get(p.u) ?? 0), 0) / preds.length;
          const hRank = Math.min(...preds.map(p => {
            const hs = nodeHandles(byId.get(p.u).nodeType).map(h => h.id);
            const i = hs.indexOf(p.h);
            return i < 0 ? 99 : i;
          }));
          score.set(id, avg + hRank * 0.01 + idx * 0.0001);
        });
        layer.sort((a, b) => score.get(a) - score.get(b));
      }
    }
    const colHeights = layers.map(layer => layer.reduce((s, id, i) => s + heightOf(id) + (i ? V_GAP : 0), 0));
    const maxH = Math.max(...colHeights, 0);
    layers.forEach((layer, r) => {
      const x = r * (NODE_W + H_GAP);
      let y = curBandY + (maxH - colHeights[r]) / 2;
      for (const id of layer) {
        const n = byId.get(id);
        n.position = { x: Math.round(x), y: Math.round(y) };
        y += heightOf(id) + V_GAP;
      }
    });
    curBandY += maxH + BAND_GAP;
  }
  if (before === flowSnapshot()) {
    fitView();
    toast("当前已是自动排版结果");
    return;
  }
  commitHistory(before, "自动排版");
  renderCanvas();
  updateSelection();
  markDirty();
  fitView();
}

function bindCanvas() {
  const vp = $("#fl-viewport");
  vp.addEventListener("wheel", e => {
    e.preventDefault();
    const old = FL.zoom;
    FL.zoom = Math.min(1.6, Math.max(0.3, FL.zoom * (e.deltaY > 0 ? 0.9 : 1.1)));
    const r = vp.getBoundingClientRect();
    const mx = e.clientX - r.left, my = e.clientY - r.top;
    FL.pan.x = mx - (mx - FL.pan.x) * FL.zoom / old;
    FL.pan.y = my - (my - FL.pan.y) * FL.zoom / old;
    applyTransform();
  }, { passive: false });

  // 背景平移
  vp.addEventListener("pointerdown", e => {
    if (e.target !== vp && !e.target.classList.contains("fl-stage") && e.target.id !== "fl-edges") return;
    if (e.target.tagName === "path" || e.target.tagName === "rect" || e.target.tagName === "text") return;
    FL.panning = { x: e.clientX - FL.pan.x, y: e.clientY - FL.pan.y };
    vp.setPointerCapture(e.pointerId);
  });
  vp.addEventListener("pointermove", e => {
    if (FL.panning) { FL.pan.x = e.clientX - FL.panning.x; FL.pan.y = e.clientY - FL.panning.y; applyTransform(); }
  });
  vp.addEventListener("pointerup", () => { FL.panning = null; });

  // 节点拖动 / 选择 / 连线（事件委托）
  vp.addEventListener("pointerdown", e => {
    const handleEl = e.target.closest(".fl-handle");
    const nodeEl = e.target.closest(".fl-node");
    if (handleEl && nodeEl) {
      const source = nodeEl.dataset.id, handle = handleEl.dataset.handle;
      if (handle !== "in" && source !== "start-start") startConnection(e, source, handle);
      return;
    }
    if (nodeEl) {
      if (e.target.classList.contains("fl-node-del")) return;   // 删除按钮有自己的 handler
      startNodeDrag(e, nodeEl);
      return;
    }
  });

  // 删除按钮 / Delete 键
  vp.addEventListener("click", e => {
    const del = e.target.closest(".fl-node-del");
    if (del) {
      const id = del.closest(".fl-node").dataset.id;
      removeNode(id);
      return;
    }
    const nodeEl = e.target.closest(".fl-node");
    if (nodeEl && !FL.dragging?.moved) {
      const id = nodeEl.dataset.id;
      if (e.shiftKey) { FL.sel.has(id) ? FL.sel.delete(id) : FL.sel.add(id); }
      else { FL.sel = new Set([id]); openNodeEditor(id); }
      updateSelection();
    }
  });
  // 文档级快捷键只保留一份：重复进入流程编排页时移除旧监听，避免 Ctrl+Z 一次撤销多步
  if (FL._docKeyHandler) document.removeEventListener("keydown", FL._docKeyHandler);
  FL._docKeyHandler = e => {
    if (!$("#fl-viewport") || $("#fl-modal-mask")?.classList.contains("hidden") === false) return;
    const ae = document.activeElement;
    const tag = (ae?.tagName || "").toLowerCase();
    if (tag === "input" || tag === "textarea" || tag === "select" || ae?.isContentEditable) return;
    if ((e.ctrlKey || e.metaKey) && !e.altKey) {
      const k = (e.key || "").toLowerCase();
      if (k === "z") {
        e.preventDefault();
        if (e.shiftKey) redoFlow(); else undoFlow();
        return;
      }
      if (k === "y") {
        e.preventDefault();
        redoFlow();
        return;
      }
    }
    if ((e.key === "Delete" || e.key === "Backspace") && FL.sel.size) {
      e.preventDefault();
      const ids = [...FL.sel];
      const before = flowSnapshot();
      ids.forEach(id => removeNode(id, { skipHistory: true }));
      commitHistory(before, "删除节点");
    }
    if (e.key === "Escape") { FL.sel = new Set(); updateSelection(); }
  };
  document.addEventListener("keydown", FL._docKeyHandler);
}

function updateSelection() {
  $$(".fl-node").forEach(el => el.classList.toggle("selected", FL.sel.has(el.dataset.id)));
}

function startNodeDrag(e, nodeEl) {
  const id = nodeEl.dataset.id;
  if (!FL.sel.has(id)) { if (!e.shiftKey) FL.sel = new Set([id]); else FL.sel.add(id); updateSelection(); }
  const beforeSnap = flowSnapshot();
  const start = screenToStage(e.clientX, e.clientY);
  const origins = new Map([...FL.sel].map(sid => {
    const n = FL.nodes.find(x => x.id === sid);
    return [sid, { x: n.position.x, y: n.position.y }];
  }));
  FL.dragging = { moved: false, start, origins, id };
  const vp = $("#fl-viewport");
  const move = ev => {
    const p = screenToStage(ev.clientX, ev.clientY);
    const dx = p.x - start.x, dy = p.y - start.y;
    if (Math.abs(dx) + Math.abs(dy) > 3) FL.dragging.moved = true;
    for (const [sid, o] of origins) {
      const n = FL.nodes.find(x => x.id === sid);
      if (n) { n.position.x = Math.round(o.x + dx); n.position.y = Math.round(o.y + dy); }
    }
    FL.nodes.forEach(n => {
      const el = $(`#fl-node-${n.id}`);
      if (el && origins.has(n.id)) { el.style.left = n.position.x + "px"; el.style.top = n.position.y + "px"; }
    });
    redrawEdges();
  };
  const up = () => {
    document.removeEventListener("pointermove", move);
    document.removeEventListener("pointerup", up);
    if (FL.dragging?.moved) {
      commitHistory(beforeSnap, "移动节点");
      markDirty();
    }
    setTimeout(() => { FL.dragging = null; }, 0);
  };
  document.addEventListener("pointermove", move);
  document.addEventListener("pointerup", up);
}

function startConnection(e, source, handle) {
  FL.pendingConn = { source, handle };
  const vp = $("#fl-viewport");
  const move = ev => {
    const p = screenToStage(ev.clientX, ev.clientY);
    const a = handlePos(source, handle);
    redrawEdges(`<path d="M${a.x},${a.y} C${a.x + 70},${a.y} ${p.x - 40},${p.y} ${p.x},${p.y}" stroke="#c9571f" stroke-dasharray="6 4" fill="none" stroke-width="2"/>`);
  };
  const up = ev => {
    document.removeEventListener("pointermove", move);
    document.removeEventListener("pointerup", up);
    const el = document.elementFromPoint(ev.clientX, ev.clientY);
    const nodeEl = el && el.closest ? el.closest(".fl-node") : null;
    if (nodeEl) {
      const target = nodeEl.dataset.id;
      if (target !== source) connect(source, handle, target);
    }
    FL.pendingConn = null;
    redrawEdges();
  };
  document.addEventListener("pointermove", move);
  document.addEventListener("pointerup", up);
}

function connect(source, handle, target) {
  const before = flowSnapshot();
  FL.edges = FL.edges.filter(e => !(e.source === source && (e.sourceHandle || "out") === handle));
  FL.edges.push({ source, target, sourceHandle: handle });
  commitHistory(before, "连接节点");
  markDirty(); redrawEdges();
}

function removeNode(id, opts) {
  const before = opts?.skipHistory ? null : flowSnapshot();
  FL.nodes = FL.nodes.filter(n => n.id !== id);
  FL.edges = FL.edges.filter(e => e.source !== id && e.target !== id);
  FL.sel.delete(id);
  const el = $(`#fl-node-${id}`);
  if (el) el.remove();
  if (!opts?.skipHistory) commitHistory(before, "删除节点");
  markDirty(); redrawEdges();
  closeFlModal();
}

// ---- 添加节点 / 插入（支持在选中节点后面拼接） ----
function canvasCenterPos() {
  const vp = $("#fl-viewport");
  if (!vp) return { x: 120, y: 120 };
  const r = vp.getBoundingClientRect();
  const c = screenToStage(r.left + r.width / 2, r.top + r.height / 2);
  return { x: Math.round(c.x - NODE_W / 2 + (Math.random() - 0.5) * 80), y: Math.round(c.y - 30 + (Math.random() - 0.5) * 80) };
}

function selectedAnchor() {
  // 恰好选中一个非 start 节点时，作为插入锚点
  if (FL.sel.size !== 1) return null;
  const id = [...FL.sel][0];
  const n = FL.nodes.find(x => x.id === id);
  return n && n.nodeType !== "start" ? n : null;
}

function addNode(type) {
  if (type === "start" && FL.nodes.some(n => n.nodeType === "start")) { toast("已存在「开始」节点", true); return; }
  const before = flowSnapshot();
  const id = `n${FL.seq++}`;
  const pos = selectedAnchor()?.position || canvasCenterPos();
  const node = { id, nodeType: type, position: { x: pos.x + 240, y: pos.y }, name: "", ...defaultParams(type) };
  FL.nodes.push(node);
  $("#fl-stage").appendChild(buildNodeEl(node));
  // 插入锚点：接管锚点原有的出边（插到中间）
  const anchor = selectedAnchor();
  if (anchor) {
    const old = FL.edges.filter(e => e.source === anchor.id && (e.sourceHandle || "out") === "out");
    FL.edges = FL.edges.filter(e => e.source !== anchor.id || (e.sourceHandle || "out") !== "out");
    FL.edges.push({ source: anchor.id, target: id, sourceHandle: "out" });
    for (const o of old) FL.edges.push({ source: id, target: o.target, sourceHandle: "out" });
  }
  FL.sel = new Set([id]); updateSelection();
  commitHistory(before, "添加节点");
  markDirty(); redrawEdges();
}

// ---- AI 编排助手：ChatGPT 风格对话框 + 流式打字机输出 ----
const AI_CHAT = {
  history: [], busy: false, ctrl: null, els: null,
  // 思考模式开关：默认关闭（localStorage 记住上次选择）
  think: (() => { try { return localStorage.getItem("ai_chat_think") === "1"; } catch (e) { return false; } })(),
};

function openAiChat() {
  if (!FL.curId) { toast("先选择或新建一个流程", true); return; }
  const wrap = document.querySelector("#view .fl-wrap") || document.getElementById("view") || document.body;
  const existed = document.getElementById("ai-chat-dock");
  if (existed) { const i = $("#ai-chat-input", existed); if (i) i.focus(); return; }
  // 右侧停靠面板：不加遮罩，画布自动让出一列，仍可见可操作
  const dock = document.createElement("aside");
  dock.id = "ai-chat-dock";
  dock.className = "ai-chat-dock";
  dock.innerHTML = `
    <div class="ai-chat" role="complementary" aria-label="AI 编排助手">
      <div class="ai-chat-head">
        <div class="ai-chat-brand">
          <span class="ai-chat-avatar">AI</span>
          <div class="ai-chat-title">
            <b>AI 编排助手</b>
            <span>描述你想做的步骤，自动添加节点并连线</span>
          </div>
        </div>
        <div class="ai-chat-head-right">
          <button type="button" class="ai-think" id="ai-think-toggle" role="switch" aria-checked="false"
                  title="思考模式"><span>思考</span><i></i></button>
          <button class="ai-chat-x" id="ai-chat-close" title="收起">×</button>
        </div>
      </div>
      <div class="ai-chat-msgs" id="ai-chat-msgs"></div>
      <div class="ai-chat-compose">
        <div class="ai-chat-box">
          <textarea id="ai-chat-input" rows="1" placeholder="描述你想要的步骤，例如：加一个点击，等 3 秒，再向上滑动"></textarea>
          <button class="ai-chat-send" id="ai-chat-send">发送</button>
        </div>
        <div class="ai-chat-hint">Enter 发送 · Shift+Enter 换行 · 结果会直接应用到左侧画布，完成后记得点「保存」</div>
      </div>
    </div>`;
  wrap.appendChild(dock);
  wrap.classList.add("ai-open");

  const box = $("#ai-chat-msgs", dock);
  const input = $("#ai-chat-input", dock);
  const sendBtn = $("#ai-chat-send", dock);
  AI_CHAT.els = { dock, box, input, sendBtn };

  $("#ai-chat-close", dock).onclick = closeAiChat;
  const thinkBtn = $("#ai-think-toggle", dock);
  const syncThinkBtn = () => {
    thinkBtn.classList.toggle("on", !!AI_CHAT.think);
    thinkBtn.setAttribute("aria-checked", AI_CHAT.think ? "true" : "false");
    thinkBtn.title = AI_CHAT.think
      ? "思考模式已开启：模型先推理再回答，更慢但复杂指令更准；点击关闭"
      : "思考模式已关闭：模型直接回答，响应更快；点击开启";
  };
  syncThinkBtn();
  thinkBtn.onclick = () => {
    AI_CHAT.think = !AI_CHAT.think;
    try { localStorage.setItem("ai_chat_think", AI_CHAT.think ? "1" : "0"); } catch (e) { /* ignore */ }
    syncThinkBtn();
    input.focus();
  };
  sendBtn.onclick = () => { AI_CHAT.busy ? aiChatAbort() : aiChatSend(); };
  input.addEventListener("keydown", e => {
    if (e.key === "Enter" && !e.shiftKey && !e.isComposing) {
      e.preventDefault();
      if (!AI_CHAT.busy) aiChatSend();
    }
    if (e.key === "Escape") closeAiChat();
  });
  input.addEventListener("input", () => {
    input.style.height = "auto";
    input.style.height = Math.min(120, input.scrollHeight) + "px";
  });

  if (!AI_CHAT.history.length) {
    box.innerHTML = `
      <div class="ai-chat-empty">
        <span class="ai-chat-avatar">AI</span>
        <h4>想让画布做什么？直接说就行</h4>
        <p>我会把自然语言变成节点和连线，边生成边显示，完成后直接应用到当前画布。</p>
        <div class="ai-chat-sugs">
          <button class="ai-chat-sug" data-sug="加一个点击，等 3 秒，再向上滑动">加一个点击，等 3 秒，再向上滑动</button>
          <button class="ai-chat-sug" data-sug="删除画布里最后一个节点">删除画布里最后一个节点</button>
          <button class="ai-chat-sug" data-sug="点击之后加一个等待文字，找不到重试 10 次">点击之后加一个等待文字，找不到重试 10 次</button>
        </div>
      </div>`;
    $$(".ai-chat-sug", box).forEach(b => b.onclick = () => {
      input.value = b.dataset.sug;
      input.focus();
      input.dispatchEvent(new Event("input"));
    });
  } else {
    box.innerHTML = "";
    AI_CHAT.history.forEach(m => aiChatRenderMsg(m));
    aiChatScroll();
  }
  setTimeout(() => input.focus(), 30);
}

function closeAiChat() {
  if (AI_CHAT.busy) aiChatAbort();
  const d = document.getElementById("ai-chat-dock");
  const wrap = d && d.parentElement;
  if (d) d.remove();
  if (wrap && wrap.classList) wrap.classList.remove("ai-open");
  AI_CHAT.els = null;
}

function aiChatScroll() {
  const box = AI_CHAT.els && AI_CHAT.els.box;
  if (box) box.scrollTop = box.scrollHeight;
}

function aiChatRenderMsg(msg) {
  const box = AI_CHAT.els && AI_CHAT.els.box;
  if (!box) return null;
  const empty = box.querySelector(".ai-chat-empty");
  if (empty) empty.remove();
  const row = document.createElement("div");
  row.className = "ai-msg " + msg.role + (msg.error ? " err" : "") + (msg.thinking ? " thinking" : "") + (msg.streaming ? " streaming" : "");
  if (msg.role === "user") {
    row.innerHTML = `<div class="ai-bubble"></div>`;
    row.querySelector(".ai-bubble").textContent = msg.text;
  } else {
    row.innerHTML = `
      <span class="ai-msg-avatar">AI</span>
      <div class="ai-msg-main">
        <div class="ai-msg-think"><i></i><i></i><i></i></div>
        <div class="ai-msg-text"></div>
        <div class="ai-msg-meta"></div>
      </div>`;
    row.querySelector(".ai-msg-text").textContent = msg.text || "";
    row.querySelector(".ai-msg-meta").textContent = msg.meta || "";
  }
  box.appendChild(row);
  msg._row = row;
  return row;
}

function aiChatSyncMsg(msg) {
  const row = msg._row;
  if (!row) return;
  const txt = row.querySelector(".ai-msg-text");
  const meta = row.querySelector(".ai-msg-meta");
  if (txt) txt.textContent = msg.text || "";
  if (meta) meta.textContent = msg.meta || "";
  row.classList.toggle("thinking", !!msg.thinking);
  row.classList.toggle("streaming", !!msg.streaming);
  row.classList.toggle("err", !!msg.error);
  aiChatScroll();
}

function aiChatAbort() {
  if (AI_CHAT.ctrl) { try { AI_CHAT.ctrl.abort(); } catch (e) { /* ignore */ } }
}

async function aiChatSend() {
  if (AI_CHAT.busy || !AI_CHAT.els) return;
  const { input, sendBtn } = AI_CHAT.els;
  const text = (input.value || "").trim();
  if (!text) { input.focus(); return; }
  if (!FL.curId) { toast("先选择或新建一个流程", true); return; }
  input.value = "";
  input.style.height = "auto";

  const userMsg = { role: "user", text };
  AI_CHAT.history.push(userMsg);
  aiChatRenderMsg(userMsg);

  const aiMsg = { role: "assistant", text: "", thinking: true, streaming: false };
  AI_CHAT.history.push(aiMsg);
  aiChatRenderMsg(aiMsg);

  AI_CHAT.busy = true;
  AI_CHAT.ctrl = new AbortController();
  sendBtn.textContent = "停止";
  sendBtn.classList.add("stop");
  aiChatScroll();

  let target = "";
  let shown = 0;
  let finished = false;
  let outcome = null;
  let aborted = false;
  const pump = setInterval(() => {
    if (shown < target.length) {
      const step = Math.max(1, Math.ceil((target.length - shown) / 6));
      shown = Math.min(target.length, shown + step);
      aiMsg.text = target.slice(0, shown);
      aiMsg.thinking = false;
      aiMsg.streaming = true;
      aiChatSyncMsg(aiMsg);
    }
    if (finished && shown >= target.length) {
      clearInterval(pump);
      aiMsg.streaming = false;
      aiMsg.thinking = false;
      aiChatFinish(aiMsg, outcome, aborted);
    }
  }, 22);

  const graph = {
    nodes: FL.nodes.map(n => ({ id: n.id, type: n.nodeType, name: n.name || "", brief: nodeSummary(n) })),
    edges: FL.edges.map(e => ({ source: e.source, target: e.target })),
  };
  try {
    const resp = await fetch("/api/ai/flow-edit/stream", {
      method: "POST",
      credentials: "same-origin",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ prompt: text, graph, thinking: !!AI_CHAT.think }),
      signal: AI_CHAT.ctrl.signal,
    });
    if (!resp.ok || !resp.body) {
      let err = "";
      try { err = (await resp.json()).error || ""; } catch (e) { /* ignore */ }
      throw new Error(err || `请求失败 (${resp.status})`);
    }
    const reader = resp.body.getReader();
    const dec = new TextDecoder();
    let buf = "";
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      let idx;
      while ((idx = buf.indexOf("\n\n")) >= 0) {
        const block = buf.slice(0, idx);
        buf = buf.slice(idx + 2);
        for (const line of block.split("\n")) {
          if (!line.startsWith("data:")) continue;
          const payload = line.slice(5).trim();
          if (!payload) continue;
          let ev; try { ev = JSON.parse(payload); } catch (e) { continue; }
          if (ev.delta) target += ev.delta;
          else if (ev.done) { if (ev.reply && !target) target = ev.reply; outcome = { done: ev }; }
          else if (ev.error) outcome = { error: ev.error };
        }
      }
    }
  } catch (e) {
    if (e && e.name === "AbortError") aborted = true;
    else outcome = { error: (e && e.message) || String(e) };
  } finally {
    finished = true;
    AI_CHAT.busy = false;
    AI_CHAT.ctrl = null;
    if (AI_CHAT.els && AI_CHAT.els.sendBtn === sendBtn) {
      sendBtn.textContent = "发送";
      sendBtn.classList.remove("stop");
    }
  }
}

function aiChatFinish(msg, outcome, aborted) {
  if (aborted) {
    msg.meta = "已停止生成";
  } else if (outcome && outcome.done) {
    const ops = outcome.done.ops || [];
    if (ops.length) {
      try {
        const before = flowSnapshot();
        const applied = applyAiOps(ops);
        commitHistory(before, "AI 编排");
        FL.sel = new Set(applied.newIds); updateSelection();
        renderCanvas(); redrawEdges(); markDirty();
        const bits = [];
        if (applied.added) bits.push(`新增 ${applied.added} 个节点`);
        const rest = ops.length - ops.filter(o => o.op === "add").length;
        if (rest > 0) bits.push(`连线/修改 ${rest} 处`);
        msg.meta = `已应用到画布：${bits.join("，") || "操作已完成"}（记得点「保存」）`;
      } catch (e) {
        msg.error = true;
        msg.meta = `应用失败：${(e && e.message) || e}`;
      }
    } else {
      msg.meta = "没有可应用到画布的操作" + (outcome.done.note ? `：${outcome.done.note}` : "");
    }
    if (!msg.text && outcome.done.reply) msg.text = outcome.done.reply;
  } else if (outcome && outcome.error) {
    if (!msg.text) { msg.text = outcome.error; msg.error = true; }
    else msg.meta = outcome.error;
  } else if (!msg.text) {
    msg.text = "（没有返回内容）";
  }
  aiChatSyncMsg(msg);
  if (!AI_CHAT.busy && AI_CHAT.els) AI_CHAT.els.input.focus();
}

/** 应用 AI 返回的操作序列：add/connect/set/delete。返回 {added, newIds} */
function applyAiOps(ops) {
  const idMap = {};                                  // tempId -> 真实节点 id
  const nodeById = id => FL.nodes.find(n => n.id === id);
  const resolve = ref => ref === "start"
    ? (FL.nodes.find(n => n.nodeType === "start") || {}).id
    : (idMap[ref] || String(ref));
  let added = 0; const newIds = [];

  // 1) 添加节点（先建齐，连线阶段统一布局）
  for (const op of ops) {
    if (op.op !== "add" || !TYPE_META[op.type]) continue;
    if (op.type === "start" && FL.nodes.some(n => n.nodeType === "start")) continue;
    const id = `n${FL.seq++}`;
    idMap[op.tempId] = id;
    const node = { id, nodeType: op.type, position: canvasCenterPos(),
                   name: String(op.name || ""), ...defaultParams(op.type), ...(op.params || {}) };
    FL.nodes.push(node); added++; newIds.push(id);
  }

  // 2) 连线 + 链式布局（新节点沿连线依次向右排开）
  for (const op of ops) {
    if (op.op !== "connect") continue;
    const from = nodeById(resolve(op.from)), to = nodeById(resolve(op.to));
    if (!from || !to || from === to) continue;
    if (!to._aiPlaced && newIds.includes(to.id)) {
      to.position = { x: from.position.x + 240, y: from.position.y };
      to._aiPlaced = true;
    }
    const handle = op.handle || "out";
    if (!FL.edges.some(e => e.source === from.id && e.target === to.id && (e.sourceHandle || "out") === handle))
      FL.edges.push({ source: from.id, target: to.id, sourceHandle: handle });
  }
  // 从 start 之外没有任何连入的新节点也横向排开，避免叠在一起
  newIds.forEach((nid, i) => {
    const n = nodeById(nid);
    if (!n._aiPlaced) { n.position = { x: canvasCenterPos().x + i * 240, y: canvasCenterPos().y + i * 90 }; }
  });

  // 3) 修改 / 删除已有节点
  for (const op of ops) {
    if (op.op === "set") {
      const n = nodeById(resolve(op.id));
      if (n && typeof op.params === "object" && op.params) Object.assign(n, op.params);
    } else if (op.op === "delete") {
      const n = nodeById(resolve(op.id));
      if (n && n.nodeType !== "start") {
        FL.nodes = FL.nodes.filter(x => x.id !== n.id);
        FL.edges = FL.edges.filter(e => e.source !== n.id && e.target !== n.id);
      }
    }
  }
  FL.nodes.forEach(n => { delete n._aiPlaced; });
  return { added, newIds };
}

// ---- 工具库 ----
async function saveSelectionAsTool() {
  const selected = FL.nodes.filter(n => FL.sel.has(n.id) && n.nodeType !== "start");
  if (!selected.length) { toast("先按住 Shift 点选要保存的节点（开始节点除外）", true); return; }
  const name = (await uiPrompt("给这个工具起个名字（供画布随时调用）："));
  if (!name || !name.trim()) return;
  const idSet = new Set(selected.map(n => n.id));
  const innerEdges = FL.edges.filter(e => idSet.has(e.source) && idSet.has(e.target));
  const minX = Math.min(...selected.map(n => n.position.x));
  const minY = Math.min(...selected.map(n => n.position.y));
  const frag = {
    version: 2,
    nodes: selected.map(n => {
      const { id, nodeType, position, ...params } = n;
      const out = { id, type: nodeType, ...params };
      if ("name" in out && !String(out.name || "").trim()) delete out.name;
      out.position = { x: Math.round(position.x - minX), y: Math.round(position.y - minY) };
      return out;
    }),
    edges: innerEdges.map(e => ({ source: e.source, target: e.target, sourceHandle: e.sourceHandle || "out" })),
  };
  try {
    await api("/api/tools", { method: "POST", body: { name: name.trim(), fragment: frag } });
    toast(`工具「${name.trim()}」已保存（${selected.length} 节点）`);
  } catch (e) { toast(e.message, true); }
}

async function openToolLibrary() {
  let tools = [];
  try { tools = (await api("/api/tools")).tools; } catch (e) { toast(e.message, true); return; }
  // 网页录制库（当前运行设备的 deviceId）
  const row = FL.runDevRow || (DEVICES[0] && DEVICES[0].id);
  const devObj = DEVICES.find(d => d.id === row);
  let records = [];
  if (devObj) {
    try { records = (await api(`/api/records?device=${encodeURIComponent(devObj.deviceId)}`)).records || []; } catch (e) { /* ignore */ }
  }
  openFlModal("工具库", `
    <div style="margin-bottom:6px"><b>内置工具</b><span class="tpl-meta" style="margin-left:8px">一键插入，插入后双击节点编辑参数</span></div>
    <div class="tpl-list" id="builtin-list">
      <div class="tpl-item">
        <div class="tpl-info"><span class="tpl-name">🤖 大模型理解</span>
          <span class="tpl-meta">截取区域画面发给大模型识别（区域在取点工具框选）</span></div>
        <div class="tpl-actions"><button class="btn tiny orange" data-builtin="ai_region">插入画布</button></div>
      </div>
      <div class="tpl-item">
        <div class="tpl-info"><span class="tpl-name">🔢 数字判断</span>
          <span class="tpl-meta">截区域让大模型读数字并与目标比较（≥/≤/=），不满足走「否」——搜资源刷金币专用</span></div>
        <div class="tpl-actions"><button class="btn tiny orange" data-builtin="ai_number">插入画布</button></div>
      </div>
      <div class="tpl-item">
        <div class="tpl-info"><span class="tpl-name">🔤 文字识别</span>
          <span class="tpl-meta">等待屏幕出现指定文字（无障碍优先 + OCR 兜底，出现 → 是）</span></div>
        <div class="tpl-actions"><button class="btn tiny orange" data-builtin="text">插入画布</button></div>
      </div>
      <div class="tpl-item">
        <div class="tpl-info"><span class="tpl-name">🔍 找图点击</span>
          <span class="tpl-meta">截一张小图当模板，执行时整屏找它并点中心——不依赖大模型，快且免费</span></div>
        <div class="tpl-actions"><button class="btn tiny orange" data-builtin="find_tap">插入画布</button></div>
      </div>
      <div class="tpl-item">
        <div class="tpl-info"><span class="tpl-name">⏳ 等待画面</span>
          <span class="tpl-meta">等某个画面元素（模板图）出现再继续，超时走「超时」出口——加载等待专用</span></div>
        <div class="tpl-actions"><button class="btn tiny orange" data-builtin="wait_image">插入画布</button></div>
      </div>
    </div>
    <div class="tpl-tip">大模型理解/数字判断执行时用「设置」页里当前账号配置的大模型；未选区域或未填提示词会在节点里补填。</div>
    <div style="margin:14px 0 6px"><b>工具</b></div>
    <div class="tpl-list" id="tpl-list">${tools.length ? tools.map(t => `
      <div class="tpl-item" data-name="${esc(t.name)}">
        <div class="tpl-info">
          <span class="tpl-name">${esc(t.name)}</span>
          <span class="tpl-meta">${(t.fragment.nodes || []).length} 节点</span>
        </div>
        <div class="tpl-actions">
          <button class="btn tiny orange" data-insert="${esc(t.name)}">插入画布</button>
          <button class="btn tiny" data-rename="${esc(t.name)}">重命名</button>
          <button class="btn tiny danger" data-tpldel="${esc(t.name)}">删除</button>
        </div>
      </div>`).join("") : `<div class="empty-tip">工具库还是空的：在画布里选中节点后点「存为工具」</div>`}
    </div>
    <div class="tpl-tip">工具 = 画布节点组合（点击/滑动/文字识别/AI理解/延时…）。插入后自动接在选中节点的连线上。</div>
    <div style="margin:14px 0 6px"><b>网页录制</b><span class="tpl-meta" style="margin-left:8px">设备：${esc(devObj ? (devObj.name || devObj.deviceId) : "无")}</span></div>
    <div class="tpl-list" id="rec-list">${records.length ? records.map(r => `
      <div class="tpl-item">
        <div class="tpl-info"><span class="tpl-name">${esc(r.name)}</span>
          <span class="tpl-meta">${r.stepsCount} 步</span></div>
        <div class="tpl-actions">
          <button class="btn tiny orange" data-recins="${esc(r.name)}">插入画布</button>
          <button class="btn tiny" data-recmarket="${esc(r.name)}">开源</button>
          <button class="btn tiny danger" data-recdel2="${esc(r.name)}">删除</button>
        </div>
      </div>`).join("") : `<div class="empty-tip">这台设备还没有网页录制：去「工作台 → 实时监控」点「● 开始录制」，操作画面后保存</div>`}
    </div>
    <div class="tpl-tip">网页录制插入后变成一条可编辑的节点链（等待→延时、点击→点击节点、滑动→滑动节点、按键→按键节点），坐标自动换算，可在画布上随意改。</div>`);
  // 内置工具：一键插入预置节点片段
  $$("#builtin-list [data-builtin]").forEach(b => b.onclick = () => {
    const kind = b.dataset.builtin;
    const fragMap = {
      ai_region: { nodes: [{ id: "t1", type: "ai_region", area: "", prompt: "", expected: "",
                             retryTimes: 1, intervalMs: 2000, position: { x: 0, y: 0 } }], edges: [] },
      ai_number: { nodes: [{ id: "t1", type: "ai_number", area: "", prompt: "", op: "gte", target: 500000,
                             retryTimes: 1, intervalMs: 2000, position: { x: 0, y: 0 } }], edges: [] },
      text: { nodes: [{ id: "t1", type: "text", keyword: "", retryTimes: 15, intervalMs: 2000,
                        position: { x: 0, y: 0 } }], edges: [] },
      find_tap: { nodes: [{ id: "t1", type: "find_tap", tpl: "", threshold: 0.8, retryTimes: 1,
                            intervalMs: 1500, jitter: 0, position: { x: 0, y: 0 } }], edges: [] },
      wait_image: { nodes: [{ id: "t1", type: "wait_image", tpl: "", threshold: 0.8, timeoutSec: 30,
                              intervalMs: 1500, position: { x: 0, y: 0 } }], edges: [] },
    };
    const names = { ai_region: "大模型理解", ai_number: "数字判断", text: "文字识别",
                    find_tap: "找图点击", wait_image: "等待画面" };
    if (fragMap[kind]) {
      insertToolFragment({ version: 2, ...fragMap[kind] }, names[kind]);
      closeFlModal();
    }
  });
  $$("#tpl-list [data-insert]").forEach(b => b.onclick = () => {
    const t = tools.find(x => x.name === b.dataset.insert);
    if (t) { insertToolFragment(t.fragment, t.name); closeFlModal(); }
  });
  $$("#tpl-list [data-rename]").forEach(b => b.onclick = async () => {
    const nn = (await uiPrompt("新名称：", b.dataset.rename));
    if (!nn || !nn.trim()) return;
    const r = await api("/api/tools/rename", { method: "POST", body: { name: b.dataset.rename, newName: nn.trim() } });
    toast("已重命名"); openToolLibrary();
  });
  $$("#tpl-list [data-tpldel]").forEach(b => b.onclick = async () => {
    if (!(await uiConfirm(`删除工具「${b.dataset.tpldel}」？`))) return;
    await api(`/api/tools/${encodeURIComponent(b.dataset.tpldel)}`, { method: "DELETE" });
    toast("已删除"); openToolLibrary();
  });
  // 网页录制：插入画布 / 删除
  $$("#rec-list [data-recins]").forEach(b => b.onclick = async () => {
    const name = b.dataset.recins;
    if (!devObj) { toast("未识别设备", true); return; }
    try {
      const doc = await getRecordDoc(devObj.deviceId, name);
      insertRecording(doc, name);
      closeFlModal();
    } catch (e) { toast(e.message, true); }
  });
  $$("#rec-list [data-recmarket]").forEach(b => b.onclick = async () => {
    const name = b.dataset.recmarket;
    if (typeof openMarketPublishDialog !== "function") { toast("脚本市场未加载", true); return; }
    if (!devObj) { toast("未识别设备", true); return; }
    try {
      const doc = await getRecordDoc(devObj.deviceId, name);
      openMarketPublishDialog({ kind: "record", defaultTitle: name,
        payload: { screen: doc.screen, steps: doc.steps } });
    } catch (e) { toast(e.message, true); }
  });
  $$("#rec-list [data-recdel2]").forEach(b => b.onclick = async () => {
    if (!(await uiConfirm(`删除录制「${b.dataset.recdel2}」？`))) return;
    if (!devObj) return;
    await api(`/api/records/${encodeURIComponent(devObj.deviceId)}/${encodeURIComponent(b.dataset.recdel2)}`, { method: "DELETE" });
    toast("已删除"); openToolLibrary();
  });
}

/** 拉取一条网页录制的完整步骤（GET /api/records?device=X&name=Y） */
async function getRecordDoc(deviceId, name) {
  const r = await api(`/api/records?device=${encodeURIComponent(deviceId)}&name=${encodeURIComponent(name)}`);
  if (!r || !Array.isArray(r.steps)) throw new Error(r?.message || "录制不存在");
  return r;
}

/** 把网页录制转成画布节点链并插入（等待→延时、点击/长按→点击、滑动→滑动、按键→按键） */
function insertRecording(doc, name) {
  const steps = Array.isArray(doc?.steps) ? doc.steps : [];
  if (!steps.length) { toast("录制没有任何步骤", true); return; }
  const scr = Array.isArray(doc.screen) && doc.screen[0] > 0 ? doc.screen : null;
  const nx = v => scr ? +(v / scr[0]).toFixed(4) : +(v || 0).toFixed(4);
  const ny = v => scr ? +(v / scr[1]).toFixed(4) : +(v || 0).toFixed(4);
  const nodes = [], edges = [];
  let px = 0, py = 0, prev = null;
  const push = (type, params) => {
    const id = `rec${nodes.length}`;
    const node = { id, type, position: { x: px, y: py }, ...params };
    // 一列往下排，每 5 个换一列
    py += 110;
    if ((nodes.length + 1) % 5 === 0) { py = 0; px += 260; }
    if (prev) edges.push({ source: prev, target: id, sourceHandle: "out" });
    prev = id;
    nodes.push(node);
  };
  for (const s of steps) {
    if (s.type === "wait") {
      if ((s.ms || 0) >= 200) push("delay", { ms: Math.min(s.ms, 60000) });
    } else if (s.type === "tap") {
      push("tap", { x: nx(s.x), y: ny(s.y), point: "", area: "", times: 1, intervalMs: 300, jitter: 0 });
    } else if (s.type === "long_press") {
      push("long_press", { x: nx(s.x), y: ny(s.y), point: "", area: "",
        duration: Math.min(Math.max(s.duration || 800, 100), 60000), jitter: 0 });
    } else if (s.type === "swipe") {
      push("swipe", { x: nx(s.x1), y: ny(s.y1), endX: nx(s.x2), endY: ny(s.y2),
        duration: Math.min(Math.max(s.duration || 400, 50), 10000), point: "", area: "", endPoint: "", endArea: "" });
    } else if (s.type === "key") {
      push("key", { key: s.key || "back" });
    }
  }
  if (!nodes.length) { toast("录制里没有可转换的步骤", true); return; }
  insertToolFragment({ nodes, edges }, name || "网页录制");
  toast(`已插入「${name || "网页录制"}」：${nodes.length} 个节点，可在画布上直接编辑`);
}

async function insertToolFragment(frag, name) {
  const nodesIn = Array.isArray(frag?.nodes) ? frag.nodes : [];
  if (!nodesIn.length) { toast("该工具没有节点", true); return; }
  const before = flowSnapshot();
  // 位置：放在现有内容最右侧
  const maxX = FL.nodes.length ? Math.max(...FL.nodes.map(n => n.position.x)) : 0;
  const baseX = maxX + 140, baseY = 120;
  const idMap = new Map();
  const newNodes = nodesIn.map(src => {
    const { id, type, position, ...params } = src || {};
    const nid = `n${FL.seq++}`;
    idMap.set(String(id), nid);
    return { id: nid, nodeType: type, position: { x: baseX + (position?.x || 0), y: baseY + (position?.y || 0) }, ...params };
  });
  FL.nodes.push(...newNodes);
  for (const n of newNodes) $("#fl-stage").appendChild(buildNodeEl(n));
  const newEdges = (frag.edges || [])
    .filter(e => idMap.has(String(e?.source)) && idMap.has(String(e?.target)))
    .map(e => ({ source: idMap.get(String(e.source)), target: idMap.get(String(e.target)), sourceHandle: e.sourceHandle || "out" }));
  // 锚点拼接：选中的非 start 节点 → 片段入口；片段出口 → 原出边目标
  const anchor = selectedAnchor();
  const targeted = new Set((frag.edges || []).map(e => String(e?.target)));
  const hasOut = new Set((frag.edges || []).map(e => String(e?.source)));
  const entries = nodesIn.filter(fn => fn?.id && !targeted.has(String(fn.id))).map(fn => idMap.get(String(fn.id)));
  const exits = nodesIn.filter(fn => fn?.id && !hasOut.has(String(fn.id))).map(fn => idMap.get(String(fn.id)));
  if (anchor && entries.length) {
    const old = FL.edges.filter(e => e.source === anchor.id && (e.sourceHandle || "out") === "out");
    FL.edges = FL.edges.filter(e => e.source !== anchor.id || (e.sourceHandle || "out") !== "out");
    FL.edges.push({ source: anchor.id, target: entries[0], sourceHandle: "out" });
    for (const ex of (exits.length ? exits : [newNodes[newNodes.length - 1].id])) for (const o of old) FL.edges.push({ source: ex, target: o.target, sourceHandle: "out" });
  }
  FL.edges.push(...newEdges);
  FL.sel = new Set(newNodes.map(n => n.id)); updateSelection();
  commitHistory(before, name ? `插入「${name}」` : "插入片段");
  markDirty(); redrawEdges();
  toast(`已插入工具「${name}」（${newNodes.length} 节点）`);
}

// ---- 节点编辑弹窗（含截图取点 / 点位区域引用） ----
async function openNodeEditor(id) {
  const n = FL.nodes.find(x => x.id === id);
  if (!n) return;
  // 截图取点默认选中当前运行设备（含好友共享的设备），省一步手动切换
  const shotDef = (DEVICES.find(d => d.id === FL.runDevRow && d.online) || DEVICES.find(d => d.online) || {}).id;
  const devOpts = DEVICES.map(d =>
    `<option value="${d.id}" ${d.online ? "" : "disabled"} ${d.id === shotDef ? "selected" : ""}>${esc(flDevLabel(d))}</option>`).join("");
  const airDef = FL.runDevRow || (DEVICES.find(d => d.online) || {}).id;
  const airOpts = DEVICES.map(d =>
    `<option value="${d.id}" ${d.id === airDef ? "selected" : ""} ${d.online ? "" : "disabled"}>${esc(flDevLabel(d))}</option>`).join("");
  const body = `
    <div class="fl-edit">
      <div class="field"><label>节点名称（可选，留空显示参数摘要）</label>
        <input id="ne-name" maxlength="20" value="${esc(n.name || "")}"></div>
      ${["tap", "swipe"].includes(n.nodeType) ? `
      <div class="ne-pick">
        <div class="ne-pick-bar">
          <select id="ne-dev" style="max-width:140px">${shotDef ? "" : `<option value="">选择设备截图</option>`}${devOpts}</select>
          <button class="btn tiny" id="ne-shot">获取截图</button>
          <span class="ne-pick-hint" id="ne-hint">${n.nodeType === "swipe" ? "第1击起点 / 第2击终点" : "点击画面写入坐标"}</span>
        </div>
        <div class="ne-pick-stage" id="ne-stage" style="display:none">
          <img id="ne-img" draggable="false">
          <div class="coord-badge" id="ne-coord" style="display:none"></div>
        </div>
      </div>` : ""}
      ${nodeFieldsHtml(n)}
      ${n.nodeType !== "start" ? `
      <div class="ne-common">
        <div class="field-row">
          <div class="field"><label>失败重试次数（0=不重试，接口抖动/偶发失败时建议 1~3）</label>
            <input id="ne-f-retries" type="number" min="0" max="5" value="${n.retries ?? 0}"></div>
          <div class="field"><label>重试耗尽后</label>
            <select id="ne-f-failaction">
              <option value="stop" ${(n.failAction || "stop") === "stop" ? "selected" : ""}>停止流程</option>
              <option value="continue" ${n.failAction === "continue" ? "selected" : ""}>跳过，继续下一节点</option>
            </select></div>
        </div>
      </div>` : ""}
      ${n.nodeType === "ai_region" ? `
      <div class="ne-airtest">
        <div class="ne-pick-bar">
          <select id="ne-airdev" style="max-width:150px">${airOpts}</select>
          <button class="btn tiny orange" id="ne-airtest">▶ 测试识别</button>
        </div>
        <div class="ne-airresult" id="ne-airresult" style="display:none">
          <div class="ne-airrow"><img id="ne-airimg" alt="区域截图"><div class="ne-airans" id="ne-airans"></div></div>
          <div class="ne-airmeta" id="ne-airmeta"></div>
        </div>
      </div>` : ""}
      ${isDecision(n.nodeType) ? `<div class="ne-decision-hint">判断节点按「次数 × 间隔」轮询：满足走「是」出口，全部不满足走「否」出口（「否」未连线 = 中止）</div>` : ""}
      ${n.nodeType === "text" ? `<div class="ne-decision-hint">文字识别双通道：优先无障碍（快，需开启「AutoShizuku · 界面读取」），未命中自动用 OCR 插件截图识别兜底（微信等无控件树应用也能等文字；需手机安装 ShizukuOCR 插件并开启自启动，未装时自动只用无障碍）</div>` : ""}
      ${n.nodeType === "ai" ? `<div class="ne-decision-hint">AI 图片理解：截整屏发给大模型判断，回答「是」走「是」出口。大模型在平台「设置」页配置。</div>` : ""}
      ${n.nodeType === "ai_region" ? `<div class="ne-decision-hint">大模型理解：只截取所选区域的画面发给大模型（识别更准、更快）。填「期望内容」按回答匹配走出口，不填则要求模型回答是/否。大模型在平台「设置」页按账号配置。</div>` : ""}
      ${n.nodeType === "loop" ? `<div class="ne-decision-hint">循环节点：「循环」出口 → 循环体，循环体最后连回本节点；转够次数走「完成」出口继续后面步骤。循环体里的 AI/文字判断「否」连回本节点 = 不达标继续循环，「是」连到后续步骤 = 达标提前结束（跳出循环）。</div>` : ""}
    </div>`;
  openFlModal(`编辑节点 · ${typeLabel(n.nodeType)}`, body, `
    <button class="btn" id="ne-cancel">取消</button>
    <button class="btn orange" id="ne-ok">确定</button>`);

  $("#ne-cancel").onclick = closeFlModal;

  // 大模型理解：测试识别（用弹窗里当前填的区域+提示词，即时截屏裁剪发给大模型）
  if ($("#ne-airtest")) {
    $("#ne-airtest").onclick = async () => {
      const btn = $("#ne-airtest");
      const rowId = +$("#ne-airdev").value;
      const area = $("#ne-f-area")?.value || "";
      const prompt = $("#ne-f-prompt")?.value.trim() || "";
      if (!rowId) { toast("请选择测试设备", true); return; }
      if (!area) { toast("请先选择识别区域（取点工具里框选的）", true); return; }
      if (!prompt) { toast("请先填写提示词", true); return; }
      btn.disabled = true; btn.textContent = "识别中…";
      const box = $("#ne-airresult");
      box.style.display = "none";
      try {
        const r = await api("/api/ai-region/test", { method: "POST", body: { deviceId: rowId, area, prompt } });
        box.style.display = "block";
        box.classList.toggle("fail", !r.success);
        if (r.success) {
          $("#ne-airimg").src = r.image || "";
          $("#ne-airans").textContent = r.answer || "（模型没有返回内容）";
          $("#ne-airmeta").textContent = `模型：${r.model || "—"} · 区域「${area}」· 以上为模型对该区域画面的识别回答`;
        } else {
          $("#ne-airimg").removeAttribute("src");
          $("#ne-airans").textContent = r.message || "测试失败";
          $("#ne-airmeta").textContent = "";
        }
      } catch (e) {
        box.style.display = "block";
        box.classList.add("fail");
        $("#ne-airimg").removeAttribute("src");
        $("#ne-airans").textContent = "测试失败：" + e.message;
        $("#ne-airmeta").textContent = "";
      } finally {
        btn.disabled = false; btn.textContent = "▶ 测试识别";
      }
    };
  }

  // 找图/等画面节点：打开模板图库（截图 → 拖拽框选 → 命名保存 → 回填选中）
  if ($("#ne-tpl-mgr")) {
    $("#ne-tpl-mgr").onclick = () => openTplManager(name => {
      const sel = $("#ne-f-tpl");
      if (sel && name) {
        if (![...sel.options].some(o => o.value === name)) {
          const o = document.createElement("option");
          o.value = name; o.textContent = `模板·${name}`;
          sel.appendChild(o);
        }
        sel.value = name;
      }
    });
  }

  $("#ne-ok").onclick = () => {
    const before = flowSnapshot();
    n.name = $("#ne-name").value.trim();
    readNodeFields(n);
    closeFlModal();
    const el = $(`#fl-node-${n.id}`);
    if (el) {
      const fresh = buildNodeEl(n);
      el.replaceWith(fresh);
      fresh.classList.toggle("selected", FL.sel.has(n.id));
    }
    commitHistory(before, "编辑节点");
    markDirty(); redrawEdges();
  };

  // 取点区
  if ($("#ne-dev")) {
    let pickStage = "start";
    let pickImg = $("#ne-img");
    $("#ne-dev").onchange = () => { pickImg.removeAttribute("src"); $("#ne-stage").style.display = "none"; };
    $("#ne-shot").onclick = async () => {
      const rowId = +$("#ne-dev").value;
      if (!rowId) { toast("请先选择设备", true); return; }
      try {
        const resp = await fetch(`/api/devices/${rowId}/screen?q=85&w=1080`, { credentials: "same-origin" });
        if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
        const blob = await resp.blob();
        pickImg.src = URL.createObjectURL(blob);
        $("#ne-stage").style.display = "block";
      } catch (e) { toast("截图失败：" + e.message, true); }
    };
    pickImg.addEventListener("click", e => {
      const img = pickImg;
      if (!img.naturalWidth) return;
      const r = img.getBoundingClientRect();
      const scale = Math.min(r.width / img.naturalWidth, r.height / img.naturalHeight);
      const drawW = img.naturalWidth * scale, drawH = img.naturalHeight * scale;
      const offX = r.left + (r.width - drawW) / 2, offY = r.top + (r.height - drawH) / 2;
      const x = (e.clientX - offX) / drawW, y = (e.clientY - offY) / drawH;
      if (x < 0 || x > 1 || y < 0 || y > 1) return;
      const pos = { x: +x.toFixed(4), y: +y.toFixed(4) };
      if (n.nodeType === "tap") {
        n.x = pos.x; n.y = pos.y; n.point = ""; n.area = "";
        $("#ne-f-x").value = pos.x; $("#ne-f-y").value = pos.y;
        if ($("#ne-f-point")) $("#ne-f-point").value = "";
        if ($("#ne-f-area")) $("#ne-f-area").value = "";
        toast(`已写入坐标 (${pos.x}, ${pos.y})`);
      } else if (n.nodeType === "swipe") {
        if (pickStage === "start") {
          n.x = pos.x; n.y = pos.y; n.point = ""; n.area = "";
          $("#ne-f-x").value = pos.x; $("#ne-f-y").value = pos.y;
          pickStage = "end";
          $("#ne-hint").textContent = "请点击终点位置";
        } else {
          n.endX = pos.x; n.endY = pos.y; n.endPoint = ""; n.endArea = "";
          $("#ne-f-endx").value = pos.x; $("#ne-f-endy").value = pos.y;
          pickStage = "start";
          $("#ne-hint").textContent = "第1击起点 / 第2击终点";
          toast("已写入起点与终点");
        }
      }
    });
    pickImg.addEventListener("mousemove", e => {
      const img = pickImg;
      if (!img.naturalWidth) return;
      const r = img.getBoundingClientRect();
      const scale = Math.min(r.width / img.naturalWidth, r.height / img.naturalHeight);
      const drawW = img.naturalWidth * scale, drawH = img.naturalHeight * scale;
      const offX = r.left + (r.width - drawW) / 2, offY = r.top + (r.height - drawH) / 2;
      const x = (e.clientX - offX) / drawW, y = (e.clientY - offY) / drawH;
      const coord = $("#ne-coord");
      if (x < 0 || x > 1 || y < 0 || y > 1) { coord.style.display = "none"; return; }
      const sr = $("#ne-stage").getBoundingClientRect();
      coord.style.display = "block";
      coord.style.left = Math.min(e.clientX - sr.left + 12, sr.width - 90) + "px";
      coord.style.top = Math.min(e.clientY - sr.top + 12, sr.height - 28) + "px";
      coord.textContent = `${x.toFixed(3)}, ${y.toFixed(3)}`;
    });
    pickImg.addEventListener("mouseleave", () => { const c = $("#ne-coord"); if (c) c.style.display = "none"; });
  }
}

/** 各类型节点的表单字段（含点位/区域引用下拉） */
function nodeFieldsHtml(n) {
  const refData = FL._refData || { points: {}, areas: {} };

  const pointOpts = (sel) => ["<option value=''>（不引用）</option>"]
    .concat(Object.keys(refData.points || {}).map(k => `<option value="${esc(k)}" ${sel === k ? "selected" : ""}>点位·${esc(k)}</option>`)).join("");
  const areaOpts = (sel) => ["<option value=''>（不引用）</option>"]
    .concat(Object.keys(refData.areas || {}).map(k => `<option value="${esc(k)}" ${sel === k ? "selected" : ""}>区域·${esc(k)}</option>`)).join("");
  const tplOpts = (sel) => ["<option value=''>（未选择模板）</option>"]
    .concat(Object.keys(refData.tpls || {}).map(k => `<option value="${esc(k)}" ${sel === k ? "selected" : ""}>模板·${esc(k)}</option>`)).join("");

  if (n.nodeType === "tap") return `
    <div class="field"><label>点位引用（取点工具保存的点位）</label>
      <select id="ne-f-point" data-ne="point">${pointOpts(n.point)}</select></div>
    <div class="field"><label>区域引用（点击区域中心）</label>
      <select id="ne-f-area" data-ne="area">${areaOpts(n.area)}</select></div>
    <div class="field-row">
      <div class="field"><label>x（0~1）</label><input id="ne-f-x" type="number" step="0.01" min="0" max="1" value="${n.x ?? 0.5}"></div>
      <div class="field"><label>y（0~1）</label><input id="ne-f-y" type="number" step="0.01" min="0" max="1" value="${n.y ?? 0.5}"></div>
    </div>
    <div class="field-row">
      <div class="field"><label>连击次数</label><input id="ne-f-times" type="number" min="1" max="50" value="${n.times ?? 1}"></div>
      <div class="field"><label>连击间隔(ms)</label><input id="ne-f-interval" type="number" step="50" min="50" max="60000" value="${n.intervalMs ?? 300}"></div>
    </div>
    <div class="field"><label>随机偏移 ±px（0=关，防检测建议 5~20）</label>
      <input id="ne-f-jitter" type="number" min="0" max="200" value="${n.jitter ?? 0}"></div>`;
  if (n.nodeType === "long_press") return `
    <div class="field"><label>点位引用</label>
      <select id="ne-f-point" data-ne="point">${pointOpts(n.point)}</select></div>
    <div class="field"><label>区域引用（长按区域中心）</label>
      <select id="ne-f-area" data-ne="area">${areaOpts(n.area)}</select></div>
    <div class="field-row">
      <div class="field"><label>x（0~1）</label><input id="ne-f-x" type="number" step="0.01" min="0" max="1" value="${n.x ?? 0.5}"></div>
      <div class="field"><label>y（0~1）</label><input id="ne-f-y" type="number" step="0.01" min="0" max="1" value="${n.y ?? 0.5}"></div>
    </div>
    <div class="field-row">
      <div class="field"><label>长按时长(ms)</label><input id="ne-f-duration" type="number" step="100" min="100" max="60000" value="${n.duration ?? 800}"></div>
      <div class="field"><label>随机偏移 ±px</label><input id="ne-f-jitter" type="number" min="0" max="200" value="${n.jitter ?? 0}"></div>
    </div>`;
  if (n.nodeType === "swipe") return `
    <div class="field"><label>起点·点位引用</label><select id="ne-f-point" data-ne="point">${pointOpts(n.point)}</select></div>
    <div class="field-row">
      <div class="field"><label>起点 x</label><input id="ne-f-x" type="number" step="0.01" value="${n.x ?? 0.5}"></div>
      <div class="field"><label>起点 y</label><input id="ne-f-y" type="number" step="0.01" value="${n.y ?? 0.6}"></div>
    </div>
    <div class="field"><label>终点·点位引用</label><select id="ne-f-endpoint" data-ne="endPoint">${pointOpts(n.endPoint)}</select></div>
    <div class="field-row">
      <div class="field"><label>终点 x</label><input id="ne-f-endx" type="number" step="0.01" value="${n.endX ?? 0.5}"></div>
      <div class="field"><label>终点 y</label><input id="ne-f-endy" type="number" step="0.01" value="${n.endY ?? 0.25}"></div>
    </div>
    <div class="field"><label>滑动时长(ms)</label><input id="ne-f-duration" type="number" step="50" min="50" max="10000" value="${n.duration ?? 400}"></div>`;
  if (n.nodeType === "delay") return `
    <div class="field-row">
      <div class="field"><label>延时(ms)</label><input id="ne-f-ms" type="number" step="100" min="0" max="600000" value="${n.ms ?? 1000}"></div>
      <div class="field"><label>随机到(ms，留 0=固定)</label><input id="ne-f-ms2" type="number" step="100" min="0" max="600000" value="${n.ms2 ?? 0}"></div>
    </div>
    <div class="field-tip">例：ms=1000、随机到=3000 → 每次执行随机等 1~3 秒（防检测常用）。</div>`;
  if (n.nodeType === "input_text") return `
    <div class="field"><label>要输入的文字（支持中文，输入到当前焦点输入框）</label>
      <textarea id="ne-f-text" rows="2" maxlength="200" placeholder="例：你好">${esc(n.text || "")}</textarea></div>
    <div class="field"><label><input type="checkbox" id="ne-f-submit" ${n.submit ? "checked" : ""}> 输入后回车（搜索/发送）</label></div>`;
  if (n.nodeType === "screenshot") return `
    <div class="field-tip">执行到这里时截一张全屏图（1080 宽 JPEG），保存到服务器 data/screenshots/ 下，执行日志里会写明文件路径。适合留证据、跑完查看结果。</div>`;
  if (n.nodeType === "flow") return `
    <div class="field"><label>要调用的流程（勾选多个 = 执行时随机挑一个）</label>
      <div class="ne-flowlist" id="ne-flows">${(FL.list || [{ id: 0, name: n.flowName || "" }])
        .filter(f => f.id !== FL.curId).map(f => `
        <label><input type="checkbox" value="${esc(f.name)}"
          ${(n.flowNames || []).includes(f.name) || n.flowName === f.name ? "checked" : ""}> ${esc(f.name)}</label>`).join("")
        || "当前账号还没有其他流程，先新建一个"}</div></div>
    <div class="field-tip">执行到这里会完整运行选中的流程（含其内部判断/循环），再回到当前画布继续往下。
      勾选多个时每次执行随机调用其中一个——比如 A/B/C 三个打资源子流程随机开打。最深嵌套 3 层，保存前至少勾一个。</div>`;
  if (n.nodeType === "key") return `
    <div class="field"><label>按键</label><select id="ne-f-key">${Object.entries(KEY_LABELS).map(([k, v]) =>
      `<option value="${k}" ${n.key === k ? "selected" : ""}>${v}</option>`).join("")}</select></div>`;
  if (n.nodeType === "open_app") return `
    <div class="field"><label>应用名或包名</label><input id="ne-f-app" value="${esc(n.app || "")}" placeholder="例如：抖音 / com.ss.android.ugc.aweme"></div>`;
  if (n.nodeType === "text") return `
    <div class="field"><label>等待文字（屏幕上出现该文字 → 是）</label><input id="ne-f-keyword" value="${esc(n.keyword || "")}" placeholder="如：战斗结束"></div>
    <div class="field-row">
      <div class="field"><label>轮询次数</label><input id="ne-f-retry" type="number" min="1" max="200" value="${n.retryTimes ?? 15}"></div>
      <div class="field"><label>间隔(ms)</label><input id="ne-f-interval" type="number" step="500" min="200" max="60000" value="${n.intervalMs ?? 2000}"></div>
    </div>`;
  if (n.nodeType === "ai") return `
    <div class="field"><label>AI 提示词（会截屏发给大模型，回答「是/否」）</label>
      <textarea id="ne-f-prompt" rows="3" maxlength="200" placeholder="例：画面里是否出现了完成按钮？">${esc(n.prompt || "")}</textarea></div>
    <div class="field-row">
      <div class="field"><label>轮询次数</label><input id="ne-f-retry" type="number" min="1" max="50" value="${n.retryTimes ?? 1}"></div>
      <div class="field"><label>间隔(ms)</label><input id="ne-f-interval" type="number" step="500" min="500" max="60000" value="${n.intervalMs ?? 2000}"></div>
    </div>`;
  if (n.nodeType === "ai_region") return `
    <div class="field"><label>识别区域（取点工具框选的区域）</label>
      <select id="ne-f-area" data-ne="area">${areaOpts(n.area)}</select></div>
    <div class="field"><label>提示词（执行时截取该区域画面发给大模型）</label>
      <textarea id="ne-f-prompt" rows="3" maxlength="200" placeholder="例：这块区域里显示的是第几关？">${esc(n.prompt || "")}</textarea></div>
    <div class="field"><label>期望内容（可选，模型回答里包含它 → 走「是」出口；留空则要求模型只回答是/否）</label>
      <input id="ne-f-expected" maxlength="60" value="${esc(n.expected || "")}" placeholder="例：第 3 关 / 胜利 / 已完成"></div>
    <div class="field-row">
      <div class="field"><label>轮询次数</label><input id="ne-f-retry" type="number" min="1" max="50" value="${n.retryTimes ?? 1}"></div>
      <div class="field"><label>间隔(ms)</label><input id="ne-f-interval" type="number" step="500" min="500" max="60000" value="${n.intervalMs ?? 2000}"></div>
    </div>`;
  if (n.nodeType === "ai_number") return `
    <div class="field"><label>识别区域（截取这块画面让大模型读数字）</label>
      <select id="ne-f-area" data-ne="area">${areaOpts(n.area)}</select></div>
    <div class="field"><label>补充提示词（可选，默认「请识别图中显示的数字」；例如「金币栏显示的资源数量是多少」）</label>
      <textarea id="ne-f-prompt" rows="2" maxlength="120" placeholder="默认：请识别图中显示的数字">${esc(n.prompt || "")}</textarea></div>
    <div class="field-row">
      <div class="field"><label>比较方式</label>
        <select id="ne-f-op">
          <option value="gte" ${(n.op || "gte") === "gte" ? "selected" : ""}>≥ 不少于（够多才继续）</option>
          <option value="lte" ${n.op === "lte" ? "selected" : ""}>≤ 不超过</option>
          <option value="eq" ${n.op === "eq" ? "selected" : ""}>= 等于</option>
        </select></div>
      <div class="field"><label>目标数值</label><input id="ne-f-target" type="number" step="1" value="${n.target ?? 0}"></div>
    </div>
    <div class="field-row">
      <div class="field"><label>轮询次数</label><input id="ne-f-retry" type="number" min="1" max="50" value="${n.retryTimes ?? 1}"></div>
      <div class="field"><label>间隔(ms)</label><input id="ne-f-interval" type="number" step="500" min="500" max="60000" value="${n.intervalMs ?? 2000}"></div>
    </div>
    <div class="field-tip">典型用法（部落冲突搜资源）：「否」出口连回搜索对手的节点，「是」出口连进攻步骤。模型回答「50万」会自动换算成 500000 再比较；识别不到数字按不满足处理。</div>`;
  if (n.nodeType === "find_tap" || n.nodeType === "wait_image") return `
    <div class="field"><label>模板图（在截图上框选的小图，执行时整屏找它，不依赖大模型）</label>
      <div style="display:flex;gap:8px;align-items:center">
        <select id="ne-f-tpl" style="flex:1">${tplOpts(n.tpl)}</select>
        <button class="btn tiny orange" id="ne-tpl-mgr">📷 截模板</button>
      </div></div>
    <div class="field"><label>匹配阈值（0.3~0.99，越高越严格，建议 0.75~0.85）</label>
      <input id="ne-f-threshold" type="number" step="0.01" min="0.3" max="0.99" value="${n.threshold ?? 0.8}"></div>
    ${n.nodeType === "find_tap" ? `
    <div class="field-row">
      <div class="field"><label>轮询次数</label><input id="ne-f-retry" type="number" min="1" max="50" value="${n.retryTimes ?? 1}"></div>
      <div class="field"><label>间隔(ms)</label><input id="ne-f-interval" type="number" step="500" min="300" max="60000" value="${n.intervalMs ?? 1500}"></div>
    </div>
    <div class="field"><label>点击随机偏移 ±px（防检测建议 5~20）</label>
      <input id="ne-f-jitter" type="number" min="0" max="200" value="${n.jitter ?? 0}"></div>` : `
    <div class="field-row">
      <div class="field"><label>最长等待(秒)</label><input id="ne-f-timeout" type="number" min="2" max="600" value="${n.timeoutSec ?? 30}"></div>
      <div class="field"><label>轮询间隔(ms)</label><input id="ne-f-interval" type="number" step="500" min="300" max="10000" value="${n.intervalMs ?? 1500}"></div>
    </div>`}
    <div class="field-tip">${n.nodeType === "find_tap"
      ? "典型用法：截「搜索按钮」小图 → 找到就点它的中心，界面挪了也能点准。找到走「找到」，全没找到走「未找到」。"
      : "典型用法：等加载图消失 / 等结算界面出现再继续。出现走「出现」，超时走「超时」（可连到重试逻辑）。"}
    点击「📷 截模板」打开模板图库：获取截图 → 拖拽框选 → 命名保存。</div>`;
  if (n.nodeType === "var") return `
    <div class="field"><label>变量名（流程内共享，如：局数、失败次数）</label>
      <input id="ne-f-vname" maxlength="20" value="${esc(n.name || "")}" placeholder="如：局数"></div>
    <div class="field-row">
      <div class="field"><label>操作</label>
        <select id="ne-f-vmode">
          <option value="set" ${(n.mode || "set") === "set" ? "selected" : ""}>设为</option>
          <option value="add" ${n.mode === "add" ? "selected" : ""}>累加（计数器）</option>
        </select></div>
      <div class="field"><label>数值</label><input id="ne-f-vvalue" type="number" step="1" value="${n.value ?? 1}"></div>
    </div>
    <div class="field-tip">累加模式：变量当前值 + 数值（如每打完一局 +1）。配合「条件判断」实现打完 N 局自动停。</div>`;
  if (n.nodeType === "if_var") return `
    <div class="field"><label>变量名（须与「变量」节点里填的一致）</label>
      <input id="ne-f-vname" maxlength="20" value="${esc(n.name || "")}" placeholder="如：局数"></div>
    <div class="field-row">
      <div class="field"><label>比较方式</label>
        <select id="ne-f-vop">
          <option value="gte" ${(n.op || "gte") === "gte" ? "selected" : ""}>≥ 不少于</option>
          <option value="lte" ${n.op === "lte" ? "selected" : ""}>≤ 不超过</option>
          <option value="eq" ${n.op === "eq" ? "selected" : ""}>= 等于</option>
          <option value="ne" ${n.op === "ne" ? "selected" : ""}>≠ 不等于</option>
        </select></div>
      <div class="field"><label>目标数值</label><input id="ne-f-vvalue" type="number" step="1" value="${n.value ?? 1}"></div>
    </div>
    <div class="field-tip">满足走「是」，不满足走「否」。例：变量「局数」累加后判断 ≥10，「是」连「终止」节点收工。</div>`;
  if (n.nodeType === "stop") return `
    <div class="field"><label>终止说明（可选，会写进执行日志）</label>
      <input id="ne-f-stopmsg" maxlength="60" value="${esc(n.message || "")}" placeholder="如：今日 10 局已打完"></div>
    <div class="field-tip">执行到这里立刻结束整个流程（视为正常完成）。</div>`;
  if (n.nodeType === "loop") return `
    <div class="field"><label>循环次数（循环体执行几遍后走「完成」出口）</label>
      <input id="ne-f-times" type="number" min="1" max="9999" value="${n.times ?? 3}"></div>
    <div class="field-tip">用法：把「循环」出口连到循环体第一步；循环体最后一个节点再连回本节点。
      循环体里的判断节点（文字/AI/大模型理解）可以在中途提前结束循环——比如判断「是」直接连后面的步骤3，「否」连回本节点继续下一圈。</div>`;
  return "";
}

function readNodeFields(n) {
  const g = id => $(`#ne-f-${id}`);
  // 通用失败重试字段（start 节点没有）
  if (n.nodeType !== "start") {
    const rEl = $("#ne-f-retries");
    if (rEl) n.retries = Math.max(0, Math.min(5, Math.round(+rEl.value || 0)));
    const faEl = $("#ne-f-failaction");
    if (faEl) n.failAction = faEl.value;
  }
  if (n.nodeType === "tap") {
    n.point = g("point")?.value || ""; n.area = g("area")?.value || "";
    n.x = +g("x").value || 0.5; n.y = +g("y").value || 0.5;
    n.times = Math.max(1, Math.round(+g("times").value || 1));
    n.intervalMs = Math.max(50, Math.round(+g("interval").value || 300));
    n.jitter = Math.max(0, Math.round(+g("jitter").value || 0));
  } else if (n.nodeType === "long_press") {
    n.point = g("point")?.value || ""; n.area = g("area")?.value || "";
    n.x = +g("x").value || 0.5; n.y = +g("y").value || 0.5;
    n.duration = Math.max(100, Math.round(+g("duration").value || 800));
    n.jitter = Math.max(0, Math.round(+g("jitter").value || 0));
  } else if (n.nodeType === "swipe") {
    n.point = g("point")?.value || "";
    n.x = +g("x").value || 0.5; n.y = +g("y").value || 0.6;
    n.endPoint = g("endpoint")?.value || "";
    n.endX = +g("endx").value || 0.5; n.endY = +g("endy").value || 0.25;
    n.duration = Math.max(50, Math.round(+g("duration").value || 400));
  }   else if (n.nodeType === "delay") {
    n.ms = Math.max(0, Math.round(+g("ms").value || 1000));
    n.ms2 = Math.max(0, Math.round(+g("ms2")?.value || 0));
  }
  else if (n.nodeType === "input_text") {
    n.text = g("text").value;
    n.submit = !!g("submit")?.checked;
  }
  else if (n.nodeType === "flow") {
    n.flowNames = ($$("#ne-flows input:checked") || []).map(c => c.value);
    n.flowName = n.flowNames[0] || "";
  }
  else if (n.nodeType === "key") n.key = g("key").value;
  else if (n.nodeType === "open_app") n.app = g("app").value.trim();
  else if (n.nodeType === "text") {
    n.keyword = g("keyword").value.trim();
    n.retryTimes = Math.max(1, Math.round(+g("retry").value || 15));
    n.intervalMs = Math.max(200, Math.round(+g("interval").value || 2000));
  } else if (n.nodeType === "ai") {
    n.prompt = g("prompt").value.trim();
    n.retryTimes = Math.max(1, Math.round(+g("retry").value || 1));
    n.intervalMs = Math.max(500, Math.round(+g("interval").value || 2000));
  } else if (n.nodeType === "ai_region") {
    n.area = g("area")?.value || "";
    n.prompt = g("prompt").value.trim();
    n.expected = g("expected").value.trim();
    n.retryTimes = Math.max(1, Math.round(+g("retry").value || 1));
    n.intervalMs = Math.max(500, Math.round(+g("interval").value || 2000));
  } else if (n.nodeType === "ai_number") {
    n.area = g("area")?.value || "";
    n.prompt = g("prompt").value.trim();
    n.op = g("op").value;
    n.target = +g("target").value || 0;
    n.retryTimes = Math.max(1, Math.round(+g("retry").value || 1));
    n.intervalMs = Math.max(500, Math.round(+g("interval").value || 2000));
  } else if (n.nodeType === "find_tap" || n.nodeType === "wait_image") {
    n.tpl = g("tpl")?.value || "";
    n.threshold = Math.min(0.99, Math.max(0.3, +g("threshold").value || 0.8));
    n.intervalMs = Math.max(300, Math.round(+g("interval").value || 1500));
    if (n.nodeType === "find_tap") {
      n.retryTimes = Math.max(1, Math.round(+g("retry").value || 1));
      n.jitter = Math.max(0, Math.round(+g("jitter").value || 0));
    } else {
      n.timeoutSec = Math.max(2, Math.min(600, Math.round(+g("timeout").value || 30)));
    }
  } else if (n.nodeType === "var") {
    n.name = g("vname").value.trim();
    n.mode = g("vmode").value;
    n.value = +g("vvalue").value || 0;
  } else if (n.nodeType === "if_var") {
    n.name = g("vname").value.trim();
    n.op = g("vop").value;
    n.value = +g("vvalue").value || 0;
  } else if (n.nodeType === "stop") {
    n.message = g("stopmsg").value.trim();
  } else if (n.nodeType === "loop") {
    n.times = Math.max(1, Math.round(+g("times").value || 3));
  }
}

/** 图片上归一化坐标（取点/框选共用）：返回 {x,y}（0~1）或 null */
function imgNormPoint(img, e) {
  if (!img || !img.naturalWidth) return null;
  const r = img.getBoundingClientRect();
  const scale = Math.min(r.width / img.naturalWidth, r.height / img.naturalHeight);
  const drawW = img.naturalWidth * scale, drawH = img.naturalHeight * scale;
  const offX = r.left + (r.width - drawW) / 2, offY = r.top + (r.height - drawH) / 2;
  const x = (e.clientX - offX) / drawW, y = (e.clientY - offY) / drawH;
  if (x < 0 || x > 1 || y < 0 || y > 1) return null;
  return { x, y };
}

/** 模板图库对话框：选设备截图 → 拖拽框选小图 → 命名保存；已保存模板可选用/删除。
 *  保存成功后回调 onPick(模板名)（供找图/等画面节点回填）。 */
async function openTplManager(onPick) {
  await loadDevicesList();
  const defRow = (DEVICES.find(d => d.id === FL.runDevRow && d.online) || DEVICES.find(d => d.online) || DEVICES[0] || {}).id;
  openFlModal("模板图库 · 截取模板", `
    <div class="ne-pick-bar">
      <select id="tp-dev" style="max-width:150px">${DEVICES.map(d =>
        `<option value="${d.id}" ${d.id === defRow ? "selected" : ""} ${d.online ? "" : "disabled"}>${esc(flDevLabel(d))}</option>`).join("")}</select>
      <button class="btn tiny" id="tp-shot">获取截图</button>
      <span class="ne-pick-hint" id="tp-hint">在截图上按住拖拽，框选一块小图（如按钮/图标）</span>
    </div>
    <div class="ne-pick-stage" id="tp-stage" style="display:none;position:relative">
      <img id="tp-img" draggable="false">
      <div id="tp-rect" style="display:none;position:absolute;border:2px solid #c9571f;background:rgba(201,87,31,.15);pointer-events:none"></div>
    </div>
    <div class="field" style="margin-top:10px"><label>模板名称</label>
      <input id="tp-name" maxlength="20" placeholder="如：搜索按钮 / 结算图标"></div>
    <div style="text-align:right"><button class="btn orange" id="tp-save" disabled>保存模板</button></div>
    <div style="margin:14px 0 6px"><b>已有模板</b></div>
    <div class="tpl-list" id="tp-list"><div class="empty-tip">加载中…</div></div>`);

  const img = $("#tp-img"), rectEl = $("#tp-rect"), stage = $("#tp-stage");
  let rect = null;   // 归一化 {x,y,w,h}
  let downPt = null;

  const curDeviceId = () => {
    const d = DEVICES.find(x => x.id === +$("#tp-dev").value);
    return d ? d.deviceId : "";
  };

  $("#tp-dev").onchange = () => {
    img.removeAttribute("src");
    stage.style.display = "none";
    rect = null; downPt = null;
    $("#tp-save").disabled = true;
    renderTplList();
  };

  $("#tp-shot").onclick = async () => {
    const rowId = +$("#tp-dev").value;
    if (!rowId) { toast("请先选择设备", true); return; }
    try {
      const resp = await fetch(`/api/devices/${rowId}/screen?q=85&w=1080`, { credentials: "same-origin" });
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      img.src = URL.createObjectURL(await resp.blob());
      stage.style.display = "block";
      rect = null; downPt = null;
      $("#tp-save").disabled = true;
    } catch (e) { toast("截图失败：" + e.message, true); }
  };

  img.addEventListener("pointerdown", e => {
    const p = imgNormPoint(img, e);
    if (!p) return;
    downPt = p;
    e.preventDefault();
  });
  img.addEventListener("pointermove", e => {
    if (!downPt) return;
    const p = imgNormPoint(img, e);
    if (!p) return;
    const x = Math.min(downPt.x, p.x), y = Math.min(downPt.y, p.y);
    const w = Math.abs(p.x - downPt.x), h = Math.abs(p.y - downPt.y);
    rect = { x, y, w, h };
    rectEl.style.display = "block";
    renderTplRect();
  });
  function renderTplRect() {
    if (!rect || !img.naturalWidth) return;
    const ir = img.getBoundingClientRect(), sr = stage.getBoundingClientRect();
    const scale = Math.min(ir.width / img.naturalWidth, ir.height / img.naturalHeight);
    const drawW = img.naturalWidth * scale, drawH = img.naturalHeight * scale;
    const offX = ir.left - sr.left + (ir.width - drawW) / 2, offY = ir.top - sr.top + (ir.height - drawH) / 2;
    rectEl.style.left = (offX + rect.x * drawW) + "px";
    rectEl.style.top = (offY + rect.y * drawH) + "px";
    rectEl.style.width = (rect.w * drawW) + "px";
    rectEl.style.height = (rect.h * drawH) + "px";
  }
  img.addEventListener("pointerup", e => {
    if (!downPt) return;
    const p = imgNormPoint(img, e) || downPt;
    rect = {
      x: Math.min(downPt.x, p.x), y: Math.min(downPt.y, p.y),
      w: Math.abs(p.x - downPt.x), h: Math.abs(p.y - downPt.y),
    };
    downPt = null;
    if (rect.w < 0.01 || rect.h < 0.01) {
      rect = null; rectEl.style.display = "none";
      $("#tp-save").disabled = true;
      $("#tp-hint").textContent = "框选太小，请重新拖拽一块大点的区域";
      return;
    }
    renderTplRect();
    $("#tp-save").disabled = false;
    $("#tp-hint").textContent = `已框选 ${Math.round(rect.w * img.naturalWidth)}×${Math.round(rect.h * img.naturalHeight)}px，填名字后保存`;
  });

  $("#tp-save").onclick = async () => {
    if (!rect || !img.naturalWidth) return;
    const name = $("#tp-name").value.trim();
    const devId = curDeviceId();
    if (!name) { toast("请先填写模板名称", true); return; }
    if (!devId) { toast("请先选择设备", true); return; }
    const sx = Math.round(rect.x * img.naturalWidth), sy = Math.round(rect.y * img.naturalHeight);
    const sw = Math.round(rect.w * img.naturalWidth), sh = Math.round(rect.h * img.naturalHeight);
    if (sw < 8 || sh < 8) { toast("框选太小（至少 8×8 像素）", true); return; }
    const c = document.createElement("canvas");
    c.width = sw; c.height = sh;
    c.getContext("2d").drawImage(img, sx, sy, sw, sh, 0, 0, sw, sh);
    const data = c.toDataURL("image/jpeg", 0.92);
    const btn = $("#tp-save");
    btn.disabled = true; btn.textContent = "保存中…";
    try {
      const r = await api("/api/templates/save", { method: "POST", body: { device: devId, name, image: data } });
      toast(r.message || "已保存");
      if (FL._refData) FL._refData.tpls[name] = { name };
      renderTplList();
      if (onPick) { onPick(name); closeFlModal(); }
    } catch (e) { toast(e.message, true); }
    btn.disabled = false; btn.textContent = "保存模板";
  };

  async function renderTplList() {
    const box = $("#tp-list");
    if (!box) return;
    const devId = curDeviceId();
    if (!devId) { box.innerHTML = `<div class="empty-tip">未选择设备</div>`; return; }
    let tpls = [];
    try { tpls = (await api(`/api/templates?device=${encodeURIComponent(devId)}`)).templates || []; } catch (e) { /* ignore */ }
    if (!tpls.length) { box.innerHTML = `<div class="empty-tip">这台设备还没有模板：获取截图 → 拖拽框选 → 命名保存</div>`; return; }
    box.innerHTML = tpls.map(t => `
      <div class="tpl-item" data-name="${esc(t.name)}">
        <div class="tpl-info" style="flex-direction:row;align-items:center;gap:10px">
          <img class="tpl-thumb" src="data:image/jpeg;base64,${t.image}" alt="">
          <div><span class="tpl-name">${esc(t.name)}</span>
            <span class="tpl-meta">${t.w || "?"}×${t.h || "?"}px</span></div>
        </div>
        <div class="tpl-actions">
          <button class="btn tiny orange" data-pick="${esc(t.name)}">选用</button>
          <button class="btn tiny danger" data-tpldel="${esc(t.name)}">删除</button>
        </div>
      </div>`).join("");
    $$("[data-pick]", box).forEach(b => b.onclick = () => {
      if (FL._refData) FL._refData.tpls[b.dataset.pick] = { name: b.dataset.pick };
      if (onPick) { onPick(b.dataset.pick); closeFlModal(); }
    });
    $$("[data-tpldel]", box).forEach(b => b.onclick = async () => {
      if (!(await uiConfirm(`删除模板「${b.dataset.tpldel}」？引用它的找图/等画面节点将读不到它`))) return;
      try {
        await api(`/api/templates/${encodeURIComponent(b.dataset.tpldel)}?device=${encodeURIComponent(devId)}`, { method: "DELETE" });
        if (FL._refData) delete FL._refData.tpls[b.dataset.tpldel];
        toast("已删除"); renderTplList();
      } catch (e) { toast(e.message, true); }
    });
  }
  renderTplList();
}

// ---- 轻量弹窗（编辑器/工具库用，避免和全局 showModal 冲突） ----
function openFlModal(title, html, footHtml) {
  const mask = $("#fl-modal-mask"), box = $("#fl-modal");
  box.innerHTML = `
    <div class="fl-modal-head">
      <h3>${esc(title)}</h3>
      <button class="fl-modal-close" id="fl-modal-x" title="关闭">×</button>
    </div>
    <div class="fl-modal-body">${html}</div>
    ${footHtml ? `<div class="fl-modal-foot">${footHtml}</div>` : ""}`;
  mask.classList.remove("hidden");
  beautifySelects(box);
  mask.onclick = e => { if (e.target === mask) closeFlModal(); };
  $("#fl-modal-x").onclick = closeFlModal;
}
function closeFlModal() {
  const mask = $("#fl-modal-mask");
  if (!mask || mask.classList.contains("hidden")) return;
  mask.classList.add("modal-closing");
  setTimeout(() => { mask.classList.add("hidden"); mask.classList.remove("modal-closing"); }, 160);
}

// ---------------------------------------------------------------- 启动钩子

// （点位库预加载已并入 renderFlows 开头）
