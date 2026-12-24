/* AutoShizuku 通用 UI 组件：自定义下拉框 / 确认框 / 输入框 / 自动美化 */
"use strict";

// ---------------------------------------------------------------- 自定义下拉框

function _selBuildMenu(sel) {
  const rect = sel._selTrig.getBoundingClientRect();
  const menu = document.createElement("div");
  menu.className = "sel-menu";
  const opts = Array.from(sel.options);
  const hasPlaceholder = opts.length && opts[0].value === "";
  opts.forEach(o => {
    if (o.disabled) return;
    const item = document.createElement("div");
    item.className = "sel-item" + (o.selected ? " sel-item-cur" : "") + (o.value === "" && hasPlaceholder ? " sel-item-ph" : "");
    item.textContent = o.textContent;
    item.onclick = e => {
      e.stopPropagation();
      if (sel.value !== o.value) {
        sel.value = o.value;
        sel.dispatchEvent(new Event("change", { bubbles: true }));
      }
      _selRefreshTrig(sel);
      closeSelMenu();
    };
    menu.appendChild(item);
  });
  menu.style.minWidth = rect.width + "px";
  let top = rect.bottom + 6, left = rect.left;
  menu.style.visibility = "hidden";
  document.body.appendChild(menu);
  const mh = menu.offsetHeight;
  if (top + mh > innerHeight - 8) top = Math.max(8, rect.top - mh - 6);
  menu.style.top = top + "px";
  menu.style.left = Math.max(8, Math.min(left, innerWidth - menu.offsetWidth - 8)) + "px";
  menu.style.visibility = "";
  return menu;
}

let _selMenuEl = null;

function closeSelMenu() {
  if (!_selMenuEl) return;
  const el = _selMenuEl;
  _selMenuEl = null;
  el.classList.add("sel-menu-out");
  setTimeout(() => el.remove(), 140);
}

function _selRefreshTrig(sel) {
  if (!sel._selTrig) return;
  const o = sel.selectedOptions[0];
  const text = o ? o.textContent : "";
  const isPh = o && o.value === "";
  sel._selTrig.querySelector(".sel-text").textContent = text;
  sel._selTrig.classList.toggle("sel-is-ph", !!isPh);
  sel._selTrig.classList.toggle("sel-disabled", !!sel.disabled);
}

function _selToggle(sel, e) {
  e.stopPropagation();
  if (sel.disabled) return;
  if (_selMenuEl) { closeSelMenu(); return; }
  _selRefreshTrig(sel);                    // 选项可能被动态重渲染过，先刷新文案
  const menu = _selBuildMenu(sel);
  _selMenuEl = menu;
  sel._selTrig.classList.add("sel-open");
  const cleanup = () => {
    sel._selTrig.classList.remove("sel-open");
    document.removeEventListener("click", onDoc);
    document.removeEventListener("keydown", onKey);
    window.removeEventListener("scroll", onScroll, true);
    window.removeEventListener("resize", onScroll);
  };
  const onDoc = ev => { if (_selMenuEl && !menu.contains(ev.target)) closeSelMenu(); };
  const onKey = ev => { if (ev.key === "Escape") closeSelMenu(); };
  const onScroll = () => closeSelMenu();
  menu.addEventListener("click", ev => { setTimeout(cleanup, 0); });
  setTimeout(() => {
    document.addEventListener("click", onDoc);
    document.addEventListener("keydown", onKey);
    window.addEventListener("scroll", onScroll, true);
    window.addEventListener("resize", onScroll);
  }, 0);
  setTimeout(() => { const cur = menu.querySelector(".sel-item-cur"); if (cur) cur.scrollIntoView({ block: "nearest" }); }, 0);
}

function beautifySelects(root) {
  (root || document).querySelectorAll("select").forEach(sel => {
    if (sel._beautified) return;
    sel._beautified = true;
    const wrap = document.createElement("div");
    wrap.className = "sel-wrap";
    ["maxWidth", "width", "minWidth", "flex", "display"].forEach(k => { if (sel.style[k]) wrap.style[k] = sel.style[k]; });
    sel.parentNode.insertBefore(wrap, sel);
    const trig = document.createElement("button");
    trig.type = "button";
    trig.className = "sel-trig";
    trig.innerHTML = `<span class="sel-text"></span>
      <svg class="sel-arrow" width="10" height="6" viewBox="0 0 10 6"><path d="M1 1l4 4 4-4" stroke="#908a7e" stroke-width="1.6" fill="none" stroke-linecap="round" stroke-linejoin="round"/></svg>`;
    wrap.appendChild(trig);
    sel.classList.add("sel-native");
    wrap.appendChild(sel);
    sel._selTrig = trig;
    trig.onclick = e => { e.stopPropagation(); if (_selMenuEl) { closeSelMenu(); return; } _selToggle(sel, e); };
    _selRefreshTrig(sel);
  });
}

document.addEventListener("change", e => {
  if (e.target && e.target.tagName === "SELECT") _selRefreshTrig(e.target);
});
// 点空白处关闭菜单（capture 先于触发器事件；触发器/菜单内部点击不在此关闭）
document.addEventListener("click", e => {
  if (_selMenuEl && !_selMenuEl.contains(e.target) && !(e.target.closest && e.target.closest(".sel-wrap")))
    closeSelMenu();
}, true);

// 新增 DOM 里的 select 自动美化（弹窗、动态渲染的页面）
let _selObserverTm = null;
new MutationObserver(muts => {
  let found = false;
  for (const m of muts) for (const n of m.addedNodes) {
    if (n.nodeType !== 1) continue;
    if (n.tagName === "SELECT" || n.querySelector && n.querySelector("select")) { found = true; break; }
  }
  if (!found) return;
  clearTimeout(_selObserverTm);
  _selObserverTm = setTimeout(() => beautifySelects(document), 30);
}).observe(document.documentElement, { childList: true, subtree: true });

// 初始静态页面里的 select 也要美化
if (document.readyState !== "loading") beautifySelects(document);
else document.addEventListener("DOMContentLoaded", () => beautifySelects(document));

// ---------------------------------------------------------------- 确认框 / 输入框

function _uiDialog(html, cls) {
  const mask = document.createElement("div");
  mask.className = "ui-dlg-mask" + (cls ? " " + cls : "");
  mask.innerHTML = `<div class="ui-dlg">${html}</div>`;
  document.body.appendChild(mask);
  return mask;
}

function _uiClose(mask, outCls) {
  mask.classList.add(outCls);
  setTimeout(() => mask.remove(), 170);
}

/** 美化确认框：返回 Promise<boolean> */
function uiConfirm(message, opts) {
  opts = opts || {};
  return new Promise(resolve => {
    const mask = _uiDialog(`
      <div class="ui-dlg-title">${esc(opts.title || "确认操作")}</div>
      <div class="ui-dlg-msg">${esc(message)}</div>
      <div class="ui-dlg-btns">
        <button class="btn" data-r="0">取消</button>
        <button class="btn ${opts.danger ? "danger" : "orange"}" data-r="1">${esc(opts.okText || "确定")}</button>
      </div>`);
    mask.onclick = e => {
      if (e.target === mask) { _uiClose(mask, "ui-dlg-out"); resolve(false); return; }
      const b = e.target.closest("[data-r]");
      if (b) { _uiClose(mask, "ui-dlg-out"); resolve(b.dataset.r === "1"); }
    };
    const onKey = ev => {
      if (ev.key === "Escape") { document.removeEventListener("keydown", onKey); _uiClose(mask, "ui-dlg-out"); resolve(false); }
    };
    document.addEventListener("keydown", onKey);
    setTimeout(() => mask.querySelector("[data-r='1']").focus(), 60);
  });
}

/** 美化输入框：返回 Promise<string|null>，Esc/取消为 null */
function uiPrompt(message, value) {
  return new Promise(resolve => {
    const mask = _uiDialog(`
      <div class="ui-dlg-title">输入</div>
      <label class="ui-dlg-label">${esc(message)}</label>
      <input class="ui-dlg-input" value="${esc(value ?? "")}">
      <div class="ui-dlg-btns">
        <button class="btn" data-r="cancel">取消</button>
        <button class="btn orange" data-r="ok">确定</button>
      </div>`);
    const input = mask.querySelector(".ui-dlg-input");
    const done = v => { document.removeEventListener("keydown", onKey); _uiClose(mask, "ui-dlg-out"); resolve(v); };
    mask.onclick = e => {
      if (e.target === mask) return done(null);
      const b = e.target.closest("[data-r]");
      if (!b) return;
      if (b.dataset.r === "ok") done(input.value);
      else done(null);
    };
    const onKey = ev => {
      if (ev.key === "Enter") done(input.value);
      else if (ev.key === "Escape") done(null);
    };
    document.addEventListener("keydown", onKey);
    setTimeout(() => { input.focus(); input.select(); }, 60);
  });
}
