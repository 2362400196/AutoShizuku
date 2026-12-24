/* 我的设备 · 3D 数字孪生页（Three.js 手机模型 + 实时屏幕贴图 + 触屏映射）
 * 依赖全局：api / esc / toast / uiConfirm / showModal / control / sendKey
 * Three.js 经动态 import 加载 vendor/three.module.min.js（不阻塞首屏） */
"use strict";

const Devices3D = (() => {

  // ------------------------------------------------------------ 懒加载 Three
  let threeP = null;
  function loadThree() {
    if (!threeP) threeP = import("/static/vendor/three.module.min.js");
    return threeP;
  }

  // ------------------------------------------------------------ H.264 NAL 工具
  function splitNals(u8) {
    const nals = []; let i = 0;
    while (i < u8.length - 2) {
      if (u8[i] === 0 && u8[i + 1] === 0 && u8[i + 2] === 1) {
        let j = i + 3, end = u8.length;
        for (let k = j; k < u8.length - 2; k++) {
          if (u8[k] === 0 && u8[k + 1] === 0 && u8[k + 2] === 1) { end = k; break; }
        }
        nals.push(u8.subarray(j, end)); i = end;
      } else i++;
    }
    return nals;
  }
  function annexbToAvcc(u8) {
    const nals = splitNals(u8);
    let size = 0; nals.forEach(n => size += 4 + n.length);
    const out = new Uint8Array(size); let o = 0;
    nals.forEach(n => {
      out[o] = (n.length >>> 24) & 255; out[o + 1] = (n.length >>> 16) & 255;
      out[o + 2] = (n.length >>> 8) & 255; out[o + 3] = n.length & 255;
      out.set(n, o + 4); o += 4 + n.length;
    });
    return out;
  }
  function buildAvcDescription(sps, pps) {
    const out = new Uint8Array(11 + sps.length + pps.length);
    out[0] = 1; out[1] = sps[1]; out[2] = sps[2]; out[3] = sps[3];
    out[4] = 0xFC | 3; out[5] = 0xE0 | 1;
    out[6] = sps.length >>> 8; out[7] = sps.length & 255;
    out.set(sps, 8);
    const o = 8 + sps.length;
    out[o] = 1; out[o + 1] = pps.length >>> 8; out[o + 2] = pps.length & 255;
    out.set(pps, o + 3);
    return out;
  }

  // ------------------------------------------------------------ 实时流客户端
  // WebCodecs 硬解；不支持时自动降级为截图轮询（2fps）。返回 { close() }。
  // cb: { onMeta(meta), onFrame(frameOrBitmap), onState(text, isErr) }
  function openStream(devId, cb) {
    let closed = false, ws = null, decoder = null, poll = null;
    const handle = {
      close() {
        closed = true;
        if (poll) { clearInterval(poll); poll = null; }
        if (ws) { try { ws.onclose = null; ws.onerror = null; ws.close(); } catch (e) { /* ignore */ } ws = null; }
        if (decoder) { try { decoder.close(); } catch (e) { /* ignore */ } decoder = null; }
      }
    };

    // 截图降级
    function shoot() {
      if (poll || closed) return;
      let busy = false;
      poll = setInterval(async () => {
        if (closed || busy) return;
        busy = true;
        try {
          const resp = await fetch(`/api/devices/${devId}/screen?q=50&w=720`, { credentials: "same-origin" });
          if (!resp.ok) throw new Error("http " + resp.status);
          const bmp = await createImageBitmap(await resp.blob());
          if (!closed) cb.onFrame(bmp);
          bmp.close && bmp.close();
        } catch (e) { /* 静默重试 */ }
        busy = false;
      }, 500);
      cb.onState("截图模式（2fps）");
    }

    if (!(window.VideoDecoder && window.EncodedVideoChunk)) { shoot(); return handle; }

    const proto = location.protocol === "https:" ? "wss://" : "ws://";
    try { ws = new WebSocket(`${proto}${location.host}/api/devices/${devId}/video`); }
    catch (e) { shoot(); return handle; }
    ws.binaryType = "arraybuffer";
    ws.onmessage = ev => {
      if (closed) return;
      if (typeof ev.data === "string") {
        let msg = null; try { msg = JSON.parse(ev.data); } catch (e) { return; }
        if (msg.type === "video-meta") cb.onMeta(msg);
        else if (msg.type === "error") cb.onState(msg.message || "实时流不可用", true);
        return;
      }
      const u8 = new Uint8Array(ev.data);
      if (u8.length < 14 || u8[0] !== 2) return;
      const dv = new DataView(ev.data);
      const kind = u8[1];
      const pts = Number(dv.getBigUint64(2));
      const len = dv.getUint32(10);
      const payload = u8.subarray(14, 14 + len);
      if (kind === 1) {
        try {
          const nals = splitNals(payload);
          const sps = nals.find(n => (n[0] & 0x1f) === 7);
          const pps = nals.find(n => (n[0] & 0x1f) === 8);
          if (!sps || !pps) throw new Error("缺 SPS/PPS");
          const codec = "avc1." + [sps[1], sps[2], sps[3]]
            .map(b => b.toString(16).padStart(2, "0")).join("");
          decoder = new VideoDecoder({
            output: frame => { if (closed) frame.close(); else cb.onFrame(frame); },
            error: () => { decoder = null; shoot(); }
          });
          decoder.configure({ codec, description: buildAvcDescription(sps, pps), optimizeForLatency: true });
          cb.onState("H.264 实时流（WebCodecs 硬解码）");
        } catch (e) { shoot(); }
        return;
      }
      if (decoder && decoder.state === "configured") {
        try { decoder.decode(new EncodedVideoChunk({
          type: kind === 2 ? "key" : "delta", timestamp: pts, data: annexbToAvcc(payload) })); }
        catch (e) { /* 单包失败忽略 */ }
      }
    };
    ws.onerror = () => { if (!closed) { ws.onclose = null; ws.close(); decoder = null; shoot(); } };
    ws.onclose = () => { if (!closed) { decoder = null; shoot(); } };
    return handle;
  }

  // ------------------------------------------------------------ 3D 手机建模
  function roundedBoxGeo(THREE, w, h, d, r) {
    r = Math.min(r, w / 2 - 0.01, h / 2 - 0.01);
    const bv = Math.min(0.055, d / 2 - 0.01);           // 厚度方向倒角
    const s = new THREE.Shape();
    const x = -w / 2, y = -h / 2;
    s.moveTo(x + r, y);
    s.lineTo(x + w - r, y); s.quadraticCurveTo(x + w, y, x + w, y + r);
    s.lineTo(x + w, y + h - r); s.quadraticCurveTo(x + w, y + h, x + w - r, y + h);
    s.lineTo(x + r, y + h); s.quadraticCurveTo(x, y + h, x, y + h - r);
    s.lineTo(x, y + r); s.quadraticCurveTo(x, y, x + r, y);
    const g = new THREE.ExtrudeGeometry(s, {
      depth: Math.max(0.01, d - 2 * bv), bevelEnabled: true,
      bevelThickness: bv, bevelSize: bv * 0.96, bevelSegments: 3, curveSegments: 10
    });
    g.center();
    return g;
  }

  // 组装一台手机：壳 + 金属中框 + 屏幕（贴图） + 背面摄像头 + 侧键
  // opts: { aspect, caseColor, tex }  → { group, screen, W, H }
  function buildPhone(THREE, opts) {
    const A = Math.max(0.42, Math.min(2.4, opts.aspect || 0.462));
    let W, H;
    if (A >= 1) { W = 6.4; H = W / A; }      // 横屏设备：横放的手机
    else { H = 4.9; W = H * A; }             // 竖屏设备：竖放的手机
    const col = opts.caseColor || "#2f3e5c";
    const g = new THREE.Group();

    // 壳（略大一圈，正面留边框）
    const shell = new THREE.Mesh(
      roundedBoxGeo(THREE, W + 0.20, H + 0.20, 0.32, 0.34),
      new THREE.MeshStandardMaterial({ color: col, roughness: 0.52, metalness: 0.12 }));
    g.add(shell);

    // 机身中框（金属）
    const body = new THREE.Mesh(
      roundedBoxGeo(THREE, W + 0.05, H + 0.05, 0.25, 0.28),
      new THREE.MeshStandardMaterial({ color: "#14161b", roughness: 0.32, metalness: 0.85 }));
    body.position.z = -0.015;
    g.add(body);

    // 屏幕（正面最外层，实时画面贴图）
    const screen = new THREE.Mesh(
      new THREE.PlaneGeometry(W - 0.10, H - 0.10),
      new THREE.MeshBasicMaterial({ map: opts.tex, toneMapped: false }));
    screen.position.z = 0.166;
    screen.name = "screen";
    g.add(screen);

    // 背面摄像头模组
    const bump = new THREE.Mesh(
      roundedBoxGeo(THREE, 1.0, 1.0, 0.10, 0.26),
      new THREE.MeshStandardMaterial({ color: col, roughness: 0.45, metalness: 0.25 }));
    bump.position.set(-(W / 2 - 0.66), H / 2 - 0.66, -0.205);
    g.add(bump);
    const lensMat = new THREE.MeshStandardMaterial({ color: "#0b0d12", roughness: 0.15, metalness: 0.6 });
    const ringMat = new THREE.MeshStandardMaterial({ color: "#3a3f4c", roughness: 0.3, metalness: 0.9 });
    [[-0.22, 0.22], [0.22, -0.22]].forEach(([lx, ly]) => {
      const ring = new THREE.Mesh(new THREE.CylinderGeometry(0.17, 0.17, 0.05, 24), ringMat);
      ring.rotation.x = Math.PI / 2;
      ring.position.set(bump.position.x + lx, bump.position.y + ly, -0.265);
      g.add(ring);
      const lens = new THREE.Mesh(new THREE.CylinderGeometry(0.11, 0.11, 0.06, 24), lensMat);
      lens.rotation.x = Math.PI / 2;
      lens.position.set(bump.position.x + lx, bump.position.y + ly, -0.27);
      g.add(lens);
    });

    // 侧键：右侧电源，左侧音量长条
    const keyMat = new THREE.MeshStandardMaterial({ color: "#22252c", roughness: 0.4, metalness: 0.7 });
    const power = new THREE.Mesh(roundedBoxGeo(THREE, 0.045, 0.55, 0.09, 0.02), keyMat);
    power.position.set(W / 2 + 0.105, 0.55, 0);
    g.add(power);
    const vol = new THREE.Mesh(roundedBoxGeo(THREE, 0.045, 0.85, 0.09, 0.02), keyMat);
    vol.position.set(-(W / 2 + 0.105), 0.7, 0);
    g.add(vol);

    return { group: g, screen, W, H };
  }

  // ------------------------------------------------------------ 观景台
  // 单个 3D 视口：渲染循环 + 轨道交互（拖动旋转 / 滚轮缩放 / 双击复位）+ 屏幕射线
  function createViewer(el, opts) {
    return loadThree().then(THREE => {
      let renderer;
      try { renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true }); }
      catch (e) { el.classList.add("no3d"); return null; }
      renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
      renderer.outputColorSpace = THREE.SRGBColorSpace;
      renderer.domElement.className = "dev3-canvas";
      el.appendChild(renderer.domElement);

      const scene = new THREE.Scene();
      const camera = new THREE.PerspectiveCamera(30, 1, 0.1, 100);
      scene.add(new THREE.AmbientLight(0xffffff, 0.75));
      const key = new THREE.DirectionalLight(0xffffff, 1.5); key.position.set(3.5, 5, 6); scene.add(key);
      const fill = new THREE.DirectionalLight(0xbfd4ff, 0.6); fill.position.set(-5, 2, 2); scene.add(fill);
      const rim = new THREE.DirectionalLight(0x7ea4e8, 1.0); rim.position.set(-1, 3, -6); scene.add(rim);

      // 屏幕贴图（外部向 texCanvas 画帧）
      const texCanvas = document.createElement("canvas");
      texCanvas.width = 540; texCanvas.height = 1170;
      const texCtx = texCanvas.getContext("2d");
      const tex = new THREE.CanvasTexture(texCanvas);
      tex.colorSpace = THREE.SRGBColorSpace;
      tex.anisotropy = 4;

      let phone = buildPhone(THREE, { aspect: opts.aspect || 0.462, caseColor: opts.caseColor, tex });
      scene.add(phone.group);

      // 轨道状态
      const home = { theta: -0.55, phi: 0.14, dist: 8.4 };
      let theta = home.theta, phi = home.phi, dist = home.dist;
      let vt = 0, vp = 0, dragMode = 0, lastX = 0, lastY = 0, hover = false, disposed = false;

      function resize() {
        const w = el.clientWidth || 300, h = el.clientHeight || 240;
        renderer.setSize(w, h, false);
        camera.aspect = w / h;
        camera.updateProjectionMatrix();
      }
      resize();
      const ro = new ResizeObserver(resize); ro.observe(el);

      // 屏幕 → 设备坐标
      const ray = new THREE.Raycaster();
      const ndc = new THREE.Vector2();
      function hitScreen(cx, cy) {
        const r = renderer.domElement.getBoundingClientRect();
        ndc.set(((cx - r.left) / r.width) * 2 - 1, -(((cy - r.top) / r.height) * 2 - 1));
        ray.setFromCamera(ndc, camera);
        const hit = ray.intersectObject(phone.screen, false)[0];
        return hit ? hit.uv : null;
      }

      const dom = renderer.domElement;
      dom.addEventListener("pointerdown", e => {
        if (disposed) return;
        dom.setPointerCapture(e.pointerId);
        lastX = e.clientX; lastY = e.clientY;
        const uv = hitScreen(e.clientX, e.clientY);
        if (uv && opts.onScreenDown && opts.onScreenDown(uv, e)) { dragMode = 2; return; }
        if (opts.interactive) { dragMode = 1; vt = vp = 0; }
      });
      dom.addEventListener("pointermove", e => {
        if (!dragMode || disposed) return;
        const dx = e.clientX - lastX, dy = e.clientY - lastY;
        lastX = e.clientX; lastY = e.clientY;
        if (dragMode === 1) {
          vt = dx * 0.009; vp = dy * 0.006;
          theta += vt;
          phi = Math.max(-1.1, Math.min(1.1, phi + vp));
          opts.onOrbit && opts.onOrbit();
        } else if (dragMode === 2) {
          const uv = hitScreen(e.clientX, e.clientY);
          if (uv) opts.onScreenMove && opts.onScreenMove(uv, e);
        }
      });
      const endDrag = e => {
        if (dragMode === 2 && opts.onScreenUp) {
          const uv = hitScreen(e.clientX, e.clientY);
          opts.onScreenUp(uv, e);
        }
        dragMode = 0;
      };
      dom.addEventListener("pointerup", endDrag);
      dom.addEventListener("pointercancel", () => { dragMode = 0; });
      dom.addEventListener("wheel", e => {
        if (!opts.interactive) return;
        e.preventDefault();
        dist = Math.max(5.2, Math.min(14, dist + (e.deltaY > 0 ? 0.55 : -0.55)));
      }, { passive: false });
      dom.addEventListener("dblclick", () => { theta = home.theta; phi = home.phi; dist = home.dist; vt = vp = 0; });
      el.addEventListener("pointerenter", () => { hover = true; });
      el.addEventListener("pointerleave", () => { hover = false; });

      let frames = 0;
      function loop() {
        if (disposed || !el.isConnected) {   // 页面已切换 → 释放
          ro.disconnect(); renderer.dispose(); disposed = true;
          opts.onGone && opts.onGone();
          return;
        }
        if (dragMode === 0 && opts.autoRotate && !hover) theta += 0.004;
        if (dragMode === 0) {                // 惯性衰减
          theta += vt; phi = Math.max(-1.1, Math.min(1.1, phi + vp));
          vt *= 0.92; vp *= 0.92;
        }
        phone.group.rotation.set(phi, theta, 0);
        camera.position.set(0, 0.2, dist);
        camera.lookAt(0, 0, 0);
        renderer.render(scene, camera);
        requestAnimationFrame(loop);
      }
      requestAnimationFrame(loop);

      return {
        THREE, tex, texCtx, texCanvas,
        get frames() { return frames; },
        setAspect(aspect, caseColor) {
          scene.remove(phone.group);
          phone.group.traverse(o => { if (o.geometry) o.geometry.dispose(); if (o.material && o.material !== phone.screen.material) o.material.dispose(); });
          phone = buildPhone(THREE, { aspect, caseColor: caseColor || opts.caseColor, tex });
          phone.group.rotation.set(phi, theta, 0);
          scene.add(phone.group);
          dist = home.dist * Math.max(1, Math.max(phone.W, phone.H) / 5.0);
        },
        drawFrame(frame, meta) {
          // frame: VideoFrame（方帧，需裁黑边）或 ImageBitmap（截图，直接适配）
          const c = texCanvas;
          if (meta && meta.frame && meta.content) {
            const [fw, fh] = meta.frame, [cw, ch] = meta.content;
            if (c.width !== cw || c.height !== ch) { c.width = cw; c.height = ch; }
            texCtx.drawImage(frame, (fw - cw) / 2, (fh - ch) / 2, cw, ch, 0, 0, cw, ch);
          } else {
            const iw = frame.width, ih = frame.height;
            if (iw && ih && (c.width !== iw || c.height !== ih)) { c.width = iw; c.height = ih; }
            texCtx.drawImage(frame, 0, 0, c.width, c.height);
          }
          tex.needsUpdate = true;
          frames++;
        },
        resetView() { theta = home.theta; phi = home.phi; dist = home.dist; vt = vp = 0; },
        dispose() { disposed = true; ro.disconnect(); renderer.dispose(); dom.remove(); }
      };
    });
  }

  // ------------------------------------------------------------ 页面

  const CASE_COLORS = ["#2f3e5c", "#44444e", "#6b4632", "#2f5140", "#54437a", "#7a4a4a"];
  function caseColorFor(id) {
    const s = String(id);
    let h = 0; for (let i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) >>> 0;
    return CASE_COLORS[h % CASE_COLORS.length];
  }

  async function loadShot(devId) {
    try {
      const resp = await fetch(`/api/devices/${devId}/screen?q=45&w=540`, { credentials: "same-origin" });
      if (!resp.ok) return null;
      return await createImageBitmap(await resp.blob());
    } catch (e) { return null; }
  }

  function paintIdle(v, dev, online, shot) {
    const c = v.texCanvas, x = v.texCtx;
    c.width = 540; c.height = Math.round(540 * 2.16);
    x.fillStyle = "#07090d"; x.fillRect(0, 0, c.width, c.height);
    x.fillStyle = "#39435c"; x.font = "600 34px system-ui"; x.textAlign = "center";
    x.fillText(dev.name || dev.deviceId, c.width / 2, c.height / 2 - 26);
    x.fillStyle = online ? "#5b84c4" : "#5c5c66";
    x.font = "26px system-ui";
    x.fillText(online ? (shot ? "" : "在线 · 点击进入操作台") : "设备离线", c.width / 2, c.height / 2 + 20);
    if (shot) {
      const ar = shot.width / shot.height;
      const dh = c.height - 120, dw = dh * ar;
      x.drawImage(shot, (c.width - dw) / 2, 60, dw, dh);
    }
    v.tex.needsUpdate = true;
  }

  let seq = 0;

  async function render(view) {
    let devices = [];
    try { devices = (await api("/api/devices")).devices; } catch (e) { /* ignore */ }

    view.innerHTML = `
      <div class="page-title">我的设备</div>
      <div class="page-sub">每台设备是一台 3D 数字孪生手机 —— 点击进入操作台：拖动旋转、滚轮缩放，点屏幕即真实触控</div>
      <div class="dev3-grid" id="dev3-grid"></div>
      <div class="dev3-foot">
        <span>没看到你的设备？手机开启云端中继后去绑定。</span>
        <button class="btn orange" id="dev3-bind">＋ 绑定新设备</button>
      </div>`;

    $("#dev3-bind").onclick = () => { location.hash = "#/devices"; };
    const grid = $("#dev3-grid");

    if (!devices.length) {
      grid.innerHTML = `<div class="dev3-empty">还没有绑定设备<br>绑定一台手机，它就会出现在这里</div>`;
      return;
    }

    for (const dev of devices) {
      const card = document.createElement("div");
      card.className = "dev3-card";
      card.innerHTML = `
        <div class="dev3-stage" data-dev="${dev.id}"></div>
        <div class="dev3-meta">
          <div class="dev3-name"><span class="dot ${dev.online ? "on" : "off"}"></span>${esc(dev.name || dev.deviceId)}</div>
          <div class="dev3-acts">
            <button class="btn small" data-info="${dev.id}">信息</button>
            <button class="btn small danger" data-un="${dev.id}">解绑</button>
          </div>
        </div>`;
      grid.appendChild(card);

      $("button[data-un]", card).onclick = async e => {
        e.stopPropagation();
        if (!(await uiConfirm("确定解绑该设备？"))) return;
        await api(`/api/devices/${dev.id}`, { method: "DELETE" });
        toast("已解绑"); render(view);
      };
      $("button[data-info]", card).onclick = async e => {
        e.stopPropagation();
        try {
          const r = await api(`/api/devices/${dev.id}/info`);
          showModal("设备信息", `<pre style="white-space:pre-wrap;font-size:12px;color:#555">${esc(r.info)}</pre>`);
        } catch (err) { toast(err.message, true); }
      };

      // 3D 卡片
      const stage = $(".dev3-stage", card);
      const idn = ++seq;
      const v = await createViewer(stage, {
        autoRotate: true, interactive: false,
        caseColor: caseColorFor(dev.id),
        onScreenDown: () => false
      }).catch(() => null);
      if (!v) { stage.innerHTML = `<div class="dev3-fallback">3D 不可用</div>`; continue; }

      (async () => {
        const shot = dev.online ? await loadShot(dev.id) : null;
        if (stage.dataset.dev !== String(dev.id)) return;   // 卡片已被重绘
        paintIdle(v, dev, dev.online, shot);
      })();

      // 点击卡片手机 → 打开操作台（轻点才算，避免与自转混淆）
      let downAt = 0, downX = 0, downY = 0;
      stage.addEventListener("pointerdown", e => { downAt = Date.now(); downX = e.clientX; downY = e.clientY; });
      stage.addEventListener("pointerup", e => {
        if (Date.now() - downAt < 400 && Math.hypot(e.clientX - downX, e.clientY - downY) < 8) {
          openConsole(dev, view);
        }
      });
    }
  }

  // ------------------------------------------------------------ 3D 操作台（弹到居中的大手机）
  function openConsole(dev, view) {
    if ($("#dev3-ov")) return;
    const ov = document.createElement("div");
    ov.id = "dev3-ov";
    ov.innerHTML = `
      <div class="dev3-ov-box">
        <div class="dev3-ov-head">
          <div><b>${esc(dev.name || dev.deviceId)}</b>
            <span class="dot ${dev.online ? "on" : "off"}"></span></div>
          <button class="btn small" id="dev3-close">关闭</button>
        </div>
        <div class="dev3-stage-big" id="dev3-big"></div>
        <div class="dev3-ov-bar">
          <button class="btn small orange" id="dev3-live">▶ 实时画面</button>
          <label class="switch"><input type="checkbox" id="dev3-ctrl" checked><span class="track"></span></label>
          <span class="lbl">远程控制</span>
          <span class="dev3-keys">
            <button class="key-btn" data-key="back">返回</button>
            <button class="key-btn" data-key="home">主页</button>
            <button class="key-btn" data-key="recents">最近</button>
            <button class="key-btn" data-key="volume_up">音量+</button>
            <button class="key-btn" data-key="volume_down">音量-</button>
          </span>
          <span class="dev3-stat" id="dev3-stat">${dev.online ? "加载画面…" : "设备离线"}</span>
          <span class="dev3-hint">拖动旋转 · 滚轮缩放 · 双击复位 · 点屏幕＝触屏操作</span>
        </div>
      </div>`;
    document.body.appendChild(ov);
    requestAnimationFrame(() => ov.classList.add("show"));

    const close = () => {
      ov.classList.remove("show");
      if (stream) stream.close();
      stream = null;
      if (v) v.dispose();
      setTimeout(() => ov.remove(), 200);
    };
    $("#dev3-close", ov).onclick = close;
    ov.addEventListener("pointerdown", e => { if (e.target === ov) close(); });
    document.addEventListener("keydown", function escClose(e) {
      if (e.key === "Escape") { close(); document.removeEventListener("keydown", escClose); }
    });

    let v = null, stream = null;
    let meta = null, screenWH = null, aspect = 0.462;
    let touch = null;

    createViewer($("#dev3-big", ov), {
      interactive: true, autoRotate: false,
      caseColor: caseColorFor(dev.id),
      getScreenWH: () => screenWH,
      onScreenDown(uv) {
        if (!$("#dev3-ctrl", ov).checked || !screenWH) return false;
        touch = {
          x0: uv.x, y0: uv.y, t0: Date.now(),
          s0: { x: uv.x * screenWH[0], y: (1 - uv.y) * screenWH[1] }
        };
        return true;
      },
      onScreenMove(uv) { if (touch) touch.last = uv; },
      async onScreenUp(uv) {
        if (!touch) return;
        const t = touch; touch = null;
        const s1 = uv ? { x: uv.x * screenWH[0], y: (1 - uv.y) * screenWH[1] } : t.s0;
        const dist = Math.hypot(s1.x - t.s0.x, s1.y - t.s0.y);
        const pressMs = Date.now() - t.t0;
        try {
          if (dist < 15 && pressMs < 600) {
            await control(dev.id, "tap", { x: Math.round(t.s0.x), y: Math.round(t.s0.y) });
            toast(`已点击 (${Math.round(t.s0.x)}, ${Math.round(t.s0.y)})`);
          } else if (dist < 15) {
            await control(dev.id, "long_press", { x: Math.round(t.s0.x), y: Math.round(t.s0.y), duration: pressMs });
            toast(`已长按 ${pressMs}ms`);
          } else {
            await control(dev.id, "swipe", {
              x1: Math.round(t.s0.x), y1: Math.round(t.s0.y),
              x2: Math.round(s1.x), y2: Math.round(s1.y), duration: 400
            });
            toast("已滑动");
          }
        } catch (e) { toast(e.message, true); }
      }
    }).then(async viewer => {
      if (!viewer) { $("#dev3-stat", ov).textContent = "WebGL 不可用"; return; }
      v = viewer;

      // 初始贴图：最近截图（在线时）
      if (dev.online) {
        const shot = await loadShot(dev.id);
        if (shot) {
          screenWH = [shot.width, shot.height];
          aspect = shot.width / shot.height;
          v.setAspect(aspect);
          v.drawFrame(shot, null); shot.close();
        }
      } else {
        $("#dev3-stat", ov).textContent = "设备离线，实时画面不可用";
        $("#dev3-live", ov).disabled = true;
      }

      // 实时画面
      $("#dev3-live", ov).onclick = () => {
        if (stream) {                       // 再点 = 停止
          stream.close(); stream = null;
          $("#dev3-live", ov).textContent = "▶ 实时画面";
          $("#dev3-stat", ov).textContent = "实时画面已停止";
          return;
        }
        if (!dev.online) { toast("设备离线", true); return; }
        $("#dev3-live", ov).textContent = "■ 停止实时";
        stream = openStream(dev.id, {
          onMeta(m) {
            meta = m; screenWH = m.screen;
            const a = m.content[0] / m.content[1];
            if (Math.abs(a - aspect) > 0.02) { aspect = a; v.setAspect(a); }
            $("#dev3-stat", ov).textContent = `实时流 ${m.screen[0]}×${m.screen[1]}`;
          },
          onFrame(frame) { v.drawFrame(frame, meta); frame.close && frame.close(); },
          onState(text, isErr) { $("#dev3-stat", ov).textContent = text; }
        });
      };

      // 侧键
      $$(".dev3-keys .key-btn", ov).forEach(b => b.onclick = () => sendKey(dev.id, b.dataset.key));

      // 帧率统计
      const statTimer = setInterval(() => {
        if (!v || !ov.isConnected) { clearInterval(statTimer); return; }
        if (stream) {
          const el = $("#dev3-stat", ov);
          if (el && el.textContent.startsWith("实时流")) {
            el.textContent = `实时流 ${screenWH ? screenWH[0] + "×" + screenWH[1] : ""} · ${v.frames} 帧`;
          }
        }
      }, 1000);
    }).catch(e => { toast("3D 加载失败：" + e.message, true); close(); });
  }

  return { render };
})();
