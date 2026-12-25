/* AutoShizuku 平台：脚本市场（开源 / 下载画布流程与网页录制） */
"use strict";

const MARKET = { filter: "all", q: "", sort: "latest", items: [], _qTimer: null };

function mkDate(ts) {
  if (!ts) return "";
  const d = new Date(ts * 1000), p = n => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

function mkKindLabel(kind) { return kind === "record" ? "网页录制" : "流程画布"; }

async function renderMarket(view) {
  view.innerHTML = `
    <div class="page-title">脚本市场</div>
    <div class="page-sub">开源自己的流程画布或网页录制，也能下载别人的脚本到「流程编排」继续编辑、运行、做定时任务</div>
    <div class="panel mk-bar">
      <div class="mk-tabs" id="mk-tabs">
        <button class="mk-tab${MARKET.filter === "all" ? " active" : ""}" data-mk-filter="all">全部</button>
        <button class="mk-tab${MARKET.filter === "flow" ? " active" : ""}" data-mk-filter="flow">流程画布</button>
        <button class="mk-tab${MARKET.filter === "record" ? " active" : ""}" data-mk-filter="record">网页录制</button>
        <button class="mk-tab${MARKET.filter === "mine" ? " active" : ""}" data-mk-filter="mine">我的发布</button>
      </div>
      <input id="mk-q" class="mk-search" placeholder="搜索标题、简介、作者、标签" value="${esc(MARKET.q)}">
      <select id="mk-sort">
        <option value="latest"${MARKET.sort === "latest" ? " selected" : ""}>最新发布</option>
        <option value="downloads"${MARKET.sort === "downloads" ? " selected" : ""}>下载最多</option>
      </select>
      <button class="btn small" id="mk-refresh">刷新</button>
    </div>
    <div id="mk-notice" class="mk-notice hidden"></div>
    <div class="mk-tip">开源方式：在「流程编排」工具栏点「开源到市场」，或在「屏幕录制 / 工具库」的已保存录制旁点「开源」。画布中引用的本机点位 / 区域 / 模板图 / 子流程不会随脚本一起开源，下载后需要重新选择。</div>
    <div id="mk-list" class="mk-grid"><div class="empty-tip mk-empty">加载中…</div></div>`;

  $$("#mk-tabs .mk-tab").forEach(b => b.onclick = () => {
    MARKET.filter = b.dataset.mkFilter;
    $$("#mk-tabs .mk-tab").forEach(x => x.classList.toggle("active", x === b));
    loadMarketList();
  });
  const qInput = $("#mk-q");
  qInput.oninput = () => {
    clearTimeout(MARKET._qTimer);
    MARKET._qTimer = setTimeout(() => { MARKET.q = qInput.value.trim(); loadMarketList(); }, 280);
  };
  $("#mk-sort").onchange = () => { MARKET.sort = $("#mk-sort").value; loadMarketList(); };
  $("#mk-refresh").onclick = () => loadMarketList();
  $("#mk-list").onclick = e => {
    const dl = e.target.closest("[data-mk-dl]");
    if (dl) { marketDownload(+dl.dataset.mkDl, dl); return; }
    const dt = e.target.closest("[data-mk-detail]");
    if (dt) { marketOpenDetail(+dt.dataset.mkDetail); return; }
    const del = e.target.closest("[data-mk-del]");
    if (del) { marketDelete(+del.dataset.mkDel); return; }
  };
  await loadMarketList();
}

async function loadMarketList() {
  const box = $("#mk-list");
  if (!box) return;
  box.innerHTML = `<div class="empty-tip mk-empty">加载中…</div>`;
  const params = new URLSearchParams({
    type: MARKET.filter === "mine" ? "all" : MARKET.filter,
    q: MARKET.q,
    sort: MARKET.sort,
    mine: MARKET.filter === "mine" ? "1" : "0",
  });
  try {
    const r = await api("/api/market?" + params.toString());
    MARKET.items = r.items || [];
  } catch (e) {
    box.innerHTML = `<div class="empty-tip mk-empty">加载失败：${esc(e.message)}</div>`;
    return;
  }
  if (!$("#mk-list")) return;
  renderMarketCards();
}

function renderMarketCards() {
  const box = $("#mk-list");
  if (!box) return;
  if (!MARKET.items.length) {
    const empty = MARKET.filter === "mine"
      ? "你还没有开源过脚本：到「流程编排」点「开源到市场」，或在录制列表里点「开源」"
      : (MARKET.q ? "没有搜到相关脚本，换个关键词试试" : "脚本市场还是空的，来开源第一个脚本吧");
    box.innerHTML = `<div class="empty-tip mk-empty">${esc(empty)}</div>`;
    return;
  }
  box.innerHTML = MARKET.items.map(it => {
    const pv = (it.preview || []).slice(0, 4);
    return `<div class="mk-card">
      <div class="mk-card-top">
        <span class="mk-kind ${it.kind}">${mkKindLabel(it.kind)}</span>
        ${it.isMine ? `<span class="mk-mine">我的发布</span>` : ""}
        <span class="mk-date">${mkDate(it.createdAt)}</span>
      </div>
      <div class="mk-title">${esc(it.title)}</div>
      <div class="mk-author">by ${esc(it.author)} · ${it.kind === "flow" ? `${it.nodeCount} 个节点` : `${it.stepCount} 步`} · ${it.downloads} 次下载</div>
      <div class="mk-desc">${esc(it.description || "（作者没有填写简介）")}</div>
      ${(it.tags || []).length ? `<div class="mk-tags">${it.tags.map(t => `<span class="mk-tag">#${esc(t)}</span>`).join("")}</div>` : ""}
      <div class="mk-preview">${pv.length ? pv.map((line, i) => `<div><span class="mk-no">${i + 1}</span>${esc(line)}</div>`).join("") : "（暂无内容预览）"}${it.previewTotal > pv.length ? `<div class="mk-more">… 共 ${it.previewTotal} 项</div>` : ""}</div>
      <div class="mk-actions">
        <button class="btn tiny orange" data-mk-dl="${it.id}">下载到我的流程</button>
        <button class="btn tiny" data-mk-detail="${it.id}">详情</button>
        ${it.isMine ? `<button class="btn tiny danger" data-mk-del="${it.id}">下架</button>` : ""}
      </div>
    </div>`;
  }).join("");
}

function marketShowNotice(flowId, flowName) {
  const n = $("#mk-notice");
  if (!n) return;
  n.classList.remove("hidden");
  n.innerHTML = `<span>已下载并生成到我的流程：<b>${esc(flowName || "")}</b></span>
    <button class="btn tiny orange" id="mk-go-flows">去流程编排查看</button>`;
  $("#mk-go-flows").onclick = () => { window.__openFlowId = flowId; location.hash = "#/flows"; };
}

async function marketDownload(id, btn) {
  if (btn) { btn.disabled = true; btn.textContent = "下载中…"; }
  try {
    const r = await api(`/api/market/${id}/download`, { method: "POST" });
    window.__openFlowId = r.flowId;
    toast(r.message || "已下载到我的流程");
    marketShowNotice(r.flowId, r.flowName);
    await loadMarketList();
  } catch (e) {
    toast(e.message, true);
    if (btn) { btn.disabled = false; btn.textContent = "下载到我的流程"; }
  }
}

async function marketDelete(id) {
  const it = MARKET.items.find(x => x.id === id);
  if (!(await uiConfirm(`下架「${it ? it.title : "该脚本"}」？下架后其他用户将无法下载。`))) return;
  try {
    await api(`/api/market/${id}`, { method: "DELETE" });
    toast("已下架");
    const notice = $("#mk-notice");
    if (notice) notice.classList.add("hidden");
    await loadMarketList();
  } catch (e) { toast(e.message, true); }
}

async function marketOpenDetail(id) {
  let it = MARKET.items.find(x => x.id === id);
  if (!it) return;
  try {
    const r = await api(`/api/market/${id}`);
    if (r.item) it = r.item;
  } catch (e) { /* 用列表里已有的数据展示 */ }
  showModal(it.title, `
    <div class="mk-detail-meta">
      <span class="mk-kind ${it.kind}">${mkKindLabel(it.kind)}</span>
      <span>by ${esc(it.author)}</span>
      <span>${it.kind === "flow" ? `${it.nodeCount} 个节点` : `${it.stepCount} 步`}</span>
      <span>${it.downloads} 次下载</span>
      <span>${mkDate(it.createdAt)}</span>
    </div>
    ${it.description ? `<div class="mk-detail-desc">${esc(it.description)}</div>` : ""}
    ${(it.tags || []).length ? `<div class="mk-tags">${it.tags.map(t => `<span class="mk-tag">#${esc(t)}</span>`).join("")}</div>` : ""}
    <div class="mk-detail-list">${(it.preview || []).map((line, i) => `<div class="mk-detail-line"><span class="mk-no">${i + 1}</span><span>${esc(line)}</span></div>`).join("") || '<div class="empty-tip">没有可预览的内容</div>'}</div>
    ${it.previewTotal > (it.preview || []).length ? `<div class="tpl-tip">仅预览前 ${(it.preview || []).length} 项，共 ${it.previewTotal} 项</div>` : ""}
    <div class="mk-detail-actions">
      <button class="btn tiny orange" id="mk-detail-dl">下载到我的流程</button>
      ${it.isMine ? `<button class="btn tiny danger" id="mk-detail-del">下架</button>` : ""}
    </div>`);
  $("#mk-detail-dl").onclick = async () => {
    const b = $("#mk-detail-dl");
    b.disabled = true; b.textContent = "下载中…";
    try {
      const r = await api(`/api/market/${it.id}/download`, { method: "POST" });
      window.__openFlowId = r.flowId;
      toast(r.message || "已下载到我的流程");
      marketShowNotice(r.flowId, r.flowName);
      closeModal();
      await loadMarketList();
    } catch (e) {
      toast(e.message, true);
      b.disabled = false; b.textContent = "下载到我的流程";
    }
  };
  const delBtn = $("#mk-detail-del");
  if (delBtn) delBtn.onclick = async () => { closeModal(); await marketDelete(it.id); };
}

/** 发布到脚本市场的弹窗（流程画布 / 网页录制共用） */
function openMarketPublishDialog(opts) {
  const kind = opts.kind === "record" ? "record" : "flow";
  const tip = kind === "flow"
    ? "开源后所有用户都能在「脚本市场」看到并下载到自己的流程里。画布中的坐标、延时、文字、AI 提示词等会原样分享；引用的本机点位 / 区域 / 模板图 / 子流程不会一起开源，其他用户下载后需要重新选择。"
    : "开源后所有用户都能下载这条网页录制：下载时会自动转换成可编辑的流程节点（点击 / 滑动 / 延时 / 按键），并按录制时的屏幕分辨率换算成比例坐标。";
  showModal("开源到脚本市场", `
    <div class="mk-pub-tip">${esc(tip)}</div>
    <div class="field"><label>标题（必填，最多 60 字）</label>
      <input id="mk-pub-title" maxlength="60" value="${esc(opts.defaultTitle || "")}" placeholder="例如：每日签到自动领奖励"></div>
    <div class="field"><label>简介（选填，最多 500 字）</label>
      <textarea id="mk-pub-desc" rows="3" maxlength="500" placeholder="这个脚本是做什么的、运行前要准备什么、有什么注意事项…"></textarea></div>
    <div class="field"><label>标签（选填，逗号或空格分隔，最多 5 个）</label>
      <input id="mk-pub-tags" maxlength="60" placeholder="例如：日常, 签到, 刷资源"></div>
    <div class="mk-pub-err hidden" id="mk-pub-err"></div>
    <div class="mk-pub-actions">
      <button class="btn tiny" id="mk-pub-cancel">取消</button>
      <button class="btn tiny orange" id="mk-pub-ok">确认开源</button>
    </div>`);
  const errBox = $("#mk-pub-err");
  $("#mk-pub-cancel").onclick = () => closeModal();
  $("#mk-pub-ok").onclick = async () => {
    const title = $("#mk-pub-title").value.trim();
    if (!title) {
      errBox.textContent = "请填写标题";
      errBox.classList.remove("hidden");
      $("#mk-pub-title").focus();
      return;
    }
    const btn = $("#mk-pub-ok");
    btn.disabled = true; btn.textContent = "发布中…";
    errBox.classList.add("hidden");
    try {
      await api("/api/market/publish", {
        method: "POST",
        body: {
          kind,
          title,
          description: $("#mk-pub-desc").value.trim(),
          tags: $("#mk-pub-tags").value.trim(),
          payload: opts.payload,
        },
      });
      closeModal();
      toast("已开源到脚本市场");
      if (location.hash === "#/market") {
        const view = $("#view");
        if (view) renderMarket(view);
      }
    } catch (e) {
      errBox.textContent = e.message || "发布失败";
      errBox.classList.remove("hidden");
      btn.disabled = false; btn.textContent = "确认开源";
    }
  };
}
