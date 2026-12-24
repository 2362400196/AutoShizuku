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
  // WebCodecs 硬解。opts.fallback=true（默认）时断流降级为截图轮询；
  // fallback=false 时不降级：断流报「未投屏」，屏幕保持黑屏，每 5s 重试连接。
  // cb: { onMeta(meta), onFrame(frameOrBitmap), onState(text, isErr) }
  function openStream(devId, cb, opts = {}) {
    const fallbackShot = opts.fallback !== false;
    let closed = false, ws = null, decoder = null, poll = null, retryTm = null;
    const handle = {
      close() {
        closed = true;
        if (poll) { clearInterval(poll); poll = null; }
        if (retryTm) { clearTimeout(retryTm); retryTm = null; }
        if (ws) { try { ws.onclose = null; ws.onerror = null; ws.close(); } catch (e) { /* ignore */ } ws = null; }
        if (decoder) { try { decoder.close(); } catch (e) { /* ignore */ } decoder = null; }
      }
    };

    // 截图降级（仅卡片/兼容模式）
    function shoot() {
      if (poll || closed || !fallbackShot) return;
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

    function connect() {
      if (closed) return;
      const proto = location.protocol === "https:" ? "wss://" : "ws://";
      let ws2;
      try { ws2 = new WebSocket(`${proto}${location.host}/api/devices/${devId}/video`); }
      catch (e) { onLost(); return; }
      ws = ws2;
      ws2.binaryType = "arraybuffer";
      ws2.onmessage = ev => {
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
            cb.onState("实时投屏 · H.264 硬解码");
          } catch (e) { if (fallbackShot) shoot(); }
          return;
        }
        if (decoder && decoder.state === "configured") {
          try { decoder.decode(new EncodedVideoChunk({
            type: kind === 2 ? "key" : "delta", timestamp: pts, data: annexbToAvcc(payload) })); }
          catch (e) { /* 单包失败忽略 */ }
        }
      };
      ws2.onerror = () => { try { ws2.close(); } catch (e) { /* ignore */ } };
      ws2.onclose = () => onLost();
    }
    function onLost() {
      if (closed) return;
      decoder = null; ws = null;
      if (fallbackShot) { shoot(); return; }
      cb.onState("未投屏 · 等待手机端开启实时投屏…");
      if (!retryTm) retryTm = setTimeout(() => { retryTm = null; connect(); }, 5000);
    }
    connect();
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

      // 屏幕贴图（外部向 texCanvas 画帧）；初始为息屏黑
      const texCanvas = document.createElement("canvas");
      texCanvas.width = 540; texCanvas.height = 1170;
      const texCtx = texCanvas.getContext("2d");
      texCtx.fillStyle = "#05060a";
      texCtx.fillRect(0, 0, texCanvas.width, texCanvas.height);
      const tex = new THREE.CanvasTexture(texCanvas);
      tex.colorSpace = THREE.SRGBColorSpace;
      // NPOT 安全配置：部分 WebGL 环境（软渲染 / WebGL1 回退）下 mipmap 采样
      // 会得到「纹理不完整 → 静默黑屏」，必须线性过滤并关闭 mipmap
      tex.generateMipmaps = false;
      tex.minFilter = THREE.LinearFilter;
      tex.magFilter = THREE.LinearFilter;
      tex.wrapS = THREE.ClampToEdgeWrapping;
      tex.wrapT = THREE.ClampToEdgeWrapping;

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
      let lastInfo = null;
      function loop() {
        if (disposed || !el.isConnected) {   // 页面已切换 → 释放
          ro.disconnect(); renderer.dispose(); disposed = true;
          opts.onGone && opts.onGone();
          return;
        }
        try {
          if (dragMode === 0 && opts.autoRotate && !hover) theta += 0.004;
          if (dragMode === 0) {                // 惯性衰减
            theta += vt; phi = Math.max(-1.1, Math.min(1.1, phi + vp));
            vt *= 0.92; vp *= 0.92;
          }
          phone.group.rotation.set(phi, theta, 0);
          camera.position.set(0, 0.2, dist);
          camera.lookAt(0, 0, 0);
          renderer.render(scene, camera);
        } catch (err) {
          // 渲染异常不能让循环死亡（否则画面冻在首帧），上报并继续
          if (!renderErrAt || performance.now() - renderErrAt > 3000) {
            renderErrAt = performance.now();
            opts.onRenderError && opts.onRenderError(err);
          }
        }
        requestAnimationFrame(loop);
      }
      let renderErrAt = 0;
      requestAnimationFrame(loop);

      return {
        THREE, tex, texCtx, texCanvas, renderer, scene,
        get frames() { return frames; },
        get lastInfo() { return lastInfo; },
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
          if (frame && frame.displayWidth !== undefined) {
            lastInfo = { dw: frame.displayWidth, dh: frame.displayHeight,
              cw: frame.croppedWidth, chh: frame.croppedHeight, fmt: frame.format };
          }
          const c = texCanvas;
          const fw = frame.displayWidth || (meta && meta.frame && meta.frame[0]) || frame.width;
          const fh = frame.displayHeight || (meta && meta.frame && meta.frame[1]) || frame.height;
          if (meta && meta.content && fw && fh) {
            const [cw, ch] = meta.content;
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


  // ------------------------------------------------------------ 页面：选设备 → 全屏 3D 操作台

  const CASE_COLOR = "#f2f3f7";              // 白色手机壳
  function caseColorFor() { return CASE_COLOR; }

  // 设备选择页
  async function render(view) {
    let devices = [];
    try { devices = (await api("/api/devices")).devices; } catch (e) { /* ignore */ }

    view.innerHTML = `
      <div class="page-title">我的设备</div>
      <div class="page-sub">选择一台设备进入 3D 操作台：整个屏幕就是这台手机，屏幕上实时显示投屏画面，直接点屏幕即可真实操作</div>
      <div class="dev3-pick" id="dev3-pick"></div>
      <div class="dev3-foot">
        <span>没有你的设备？手机开启云端中继后去绑定。</span>
        <button class="btn orange" id="dev3-bind">＋ 绑定新设备</button>
      </div>`;
    $("#dev3-bind").onclick = () => { location.hash = "#/devices"; };
    const pick = $("#dev3-pick");

    if (!devices.length) {
      pick.innerHTML = `<div class="dev3-empty">还没有绑定设备<br>绑定一台手机，它就会出现在这里</div>`;
      return;
    }
    pick.innerHTML = devices.map(d => `
      <button class="dev3-pick-card ${d.online ? "" : "off"}" data-dev="${d.id}">
        <span class="dev3-pick-phone"></span>
        <span class="dev3-pick-info">
          <b>${esc(d.name || d.deviceId)}</b>
          <span class="dot ${d.online ? "on" : "off"}"></span>
          <em>${d.online ? "在线 · 点击进入" : "离线"}</em>
        </span>
      </button>`).join("");
    $$(".dev3-pick-card", pick).forEach(el => {
      el.onclick = () => {
        const dev = devices.find(d => String(d.id) === el.dataset.dev);
        if (dev) renderConsole(view, dev);
      };
    });
  }

  // 全屏 3D 操作台：整个工作区就是这台手机的 3D 场景
  function renderConsole(view, dev) {
    let v = null, stream = null;
    let meta = null, screenWH = null, aspect = 0.462;
    let touch = null, gotFrame = false;
    const optsRef = { autoRotate: true };

    view.innerHTML = `
      <div class="dev3-fs">
        <div class="dev3-fs-top">
          <button class="btn small" id="dev3-back">← 切换设备</button>
          <b class="dev3-fs-name">${esc(dev.name || dev.deviceId)}</b>
          <span class="dot ${dev.online ? "on" : "off"}"></span>
          <span class="dev3-stat" id="dev3-stat">${dev.online ? "连接投屏…" : "设备离线"}</span>
          <span class="grow"></span>
          <label class="switch"><input type="checkbox" id="dev3-ctrl" checked><span class="track"></span></label>
          <span class="lbl">远程控制</span>
          <span class="dev3-keys">
            <button class="key-btn" data-key="back">返回</button>
            <button class="key-btn" data-key="home">主页</button>
            <button class="key-btn" data-key="recents">最近</button>
            <button class="key-btn" data-key="volume_up">音量+</button>
            <button class="key-btn" data-key="volume_down">音量-</button>
          </span>
          <button class="btn small" id="dev3-full">⛶ 全屏</button>
        </div>
        <div class="dev3-fs-stage" id="dev3-stage"></div>
        <div class="dev3-fs-tip">拖动旋转 · 滚轮缩放 · 双击复位 · <b>点屏幕＝真实触控手机</b>（未投屏时屏幕为息屏黑）</div>
      </div>`;

    const stat = $("#dev3-stat", view);
    $("#dev3-back", view).onclick = () => {
      if (stream) stream.close();
      if (v) v.dispose();
      render(view);
    };
    $$(".dev3-keys .key-btn", view).forEach(b => b.onclick = () => sendKey(dev.id, b.dataset.key));
    $("#dev3-full", view).onclick = () => {
      const stage = $("#dev3-stage", view);
      if (document.fullscreenElement) document.exitFullscreen();
      else stage.requestFullscreen && stage.requestFullscreen().catch(() => toast("全屏失败", true));
    };

    createViewer($("#dev3-stage", view), {
      interactive: true,
      caseColor: caseColorFor(dev.id),
      get autoRotate() { return optsRef.autoRotate; },
      onOrbit() { optsRef.autoRotate = false; },
      onRenderError(err) { stat.textContent = "渲染异常（已自动恢复）：" + (err.message || err); },
      // 屏幕 → 真实触控
      onScreenDown(uv) {
        if (!$("#dev3-ctrl", view).checked || !screenWH) return false;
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
        if (!screenWH) return;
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
    }).then(viewer => {
      if (!viewer) { stat.textContent = "WebGL 不可用，请换 Chrome / Edge"; return; }
      v = viewer;
      window.__dev3 = viewer;   // 诊断钩子
      openLive();
      // 帧率统计 + 全黑检测（全黑基本 = 手机息屏，镜像暂停无帧）
      const statTimer = setInterval(() => {
        if (!v || !$("#dev3-stage", view).isConnected) { clearInterval(statTimer); return; }
        if (stream && gotFrame) {
          let dark = false;
          try {
            const t = v.texCanvas;
            const d = v.texCtx.getImageData(t.width >> 1, (t.height * 3) >> 2, 4, 4).data;
            dark = !d.some(x => x > 14);
          } catch (e) { /* ignore */ }
          stat.textContent = `实时投屏 ${screenWH ? screenWH[0] + "×" + screenWH[1] : ""} · ${v.frames} 帧`
            + (dark ? " · 画面全黑（手机可能已息屏，点亮手机即恢复）" : "");
        }
      }, 1000);
    }).catch(e => { stat.textContent = "3D 加载失败：" + e.message; });

    // 自动接入实时流：投屏开启即显示画面，未投屏保持息屏黑
    function openLive() {
      if (!dev.online) { stat.textContent = "设备离线，无法投屏"; return; }
      stream = openStream(dev.id, {
        onMeta(m) {
          meta = m; screenWH = m.screen;
          const a = m.content[0] / m.content[1];
          if (Math.abs(a - aspect) > 0.02) { aspect = a; v.setAspect(a); }
        },
        onFrame(frame) {
          gotFrame = true;
          optsRef.autoRotate = false;
          v.drawFrame(frame, meta);
          frame.close && frame.close();
        },
        onState(text, isErr) { stat.textContent = text; }
      }, { fallback: false });   // 不降级截图：没投屏就是息屏黑，5s 自动重连
    }
  }

  return { render };
})();
