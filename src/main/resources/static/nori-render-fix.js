/*
 * nori-render-fix.js —— 渲染黑条/黑屏（动画、页面、通知首次加载时整屏黑一下）的对照开关与诊断脚本。
 *
 * 由 LocalStaticHandler 注入入口页（不改 frontend/index.html，合 R2）。
 * 默认行为（v6）：boot-shroud（div.fixed.inset-0.bg-zinc-950，z-index 100001）只保留首次进入
 * 世界前的那一次（挡住新账户登录→ColdOpen 之间的桌面暂态），之后因壳组件重挂载再次出现时
 * 立即隐藏 —— 这是「动画/页面/通知首次加载时整屏黑一下」的根因。传 ?renderprobe=shroud 回退
 * 原样；?renderprobe=no-shroud 全局隐藏。
 * 诊断（diag）：v6 起每帧自动采样 WebGL 画布像素找半透明暗带（barTimeline / barEvents / glSamples），
 * 发现暗带即自动上报 /api/renderprobe；另有 8s 自动上报与 Ctrl+Shift+F 手动上报。
 * 其余诊断/实验模式通过 URL 参数或 localStorage 打开：
 *   http://127.0.0.1:4183/?renderprobe=no-bf
 *   http://127.0.0.1:4183/?renderprobe=no-bf-inline
 *   http://127.0.0.1:4183/?renderprobe=diag
 *   http://127.0.0.1:4183/?renderprobe=off      清除
 * 模式可逗号组合（no-bf,diag）；选定后存 localStorage（nori.renderprobe），后续访问一直生效，
 * 直到传 off 或手动清除。
 *   no-bf        全局禁用 backdrop-filter
 *   no-bf-inline 只禁用元素内联的 backdrop-filter（≈ NoriSceneEffects 的全屏模糊效果层）
 *   no-shroud    隐藏 cutscene 层的全屏黑罩（div.fixed.inset-0.bg-zinc-950，z-index 100001，
 *                打包 NormalApp 的 boot-shroud；世界绑定未就绪时覆盖全屏、就绪后 0.6s 淡出）
 *   diag         记录：跨页面 boot 计数（判断是否真整页重载）、rAF 长帧（>60ms）、
 *                webglcontextlost、window error / unhandledrejection、canvas 节点增删。
 *                数据存 window.__noriRenderProbe，黑屏后可在控制台调用
 *                __noriRenderProbe.report() 或 __noriRenderProbe.json() 查看。
 */
(function () {
  "use strict";
  var KEY = "nori.renderprobe";
  var m = /[?&]renderprobe=([^&#]+)/.exec(location.search || "");
  var fromUrl = m ? decodeURIComponent(m[1]) : "";
  var raw = "";
  try {
    if (fromUrl === "off" || fromUrl === "clear") {
      localStorage.removeItem(KEY);
      raw = "";
    } else if (fromUrl) {
      localStorage.setItem(KEY, fromUrl);
      raw = fromUrl;
    } else {
      raw = localStorage.getItem(KEY) || "";
    }
  } catch (e) {
    raw = fromUrl;
  }
  var tokens = raw.toLowerCase().split(/[,\s+]+/).filter(function (s) { return !!s; });
  var probe = (window.__noriRenderProbe = window.__noriRenderProbe || {});
  probe.mode = tokens.join(",");
  probe.tokens = tokens;
  var doc = document;
  var root = doc.documentElement;

  // 默认修复（不依赖 renderprobe 模式）：boot-shroud 只保留「首次进入世界前」的那一次
  // （新账户登录 → ColdOpen 之间挡住桌面暂态）。它首次淡出、从 DOM 移除之后即算 boot 完成；
  // 之后只要因为壳组件重挂载再次出现，就立即隐藏，避免动画/页面/通知再次整屏黑一下。
  // 传 ?renderprobe=shroud 回退为原样；?renderprobe=no-shroud 仍全局隐藏。
  var SHROUD_SEL = "div.fixed.inset-0.bg-zinc-950";
  var shroudKeepOriginal = tokens.indexOf("shroud") >= 0;
  var shroudHideAll = tokens.indexOf("no-shroud") >= 0;
  probe.shroudSeen = 0;
  probe.shroudDone = false;
  probe.shroudEvents = [];
  var shroudTracked = null;
  var shroudNote = function (how) {
    if (probe.shroudEvents.length > 60) probe.shroudEvents.shift();
    probe.shroudEvents.push({ at: Math.round(performance.now()), how: how, path: location.pathname + location.search + location.hash });
  };
  var watchShroud = function () {
    var els = doc.querySelectorAll(SHROUD_SEL);
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      if (el.__noriShroud) continue;
      el.__noriShroud = true;
      probe.shroudSeen += 1;
      shroudNote(probe.shroudDone ? "reappear" : "first");
      if (probe.shroudDone && !shroudKeepOriginal) {
        el.style.setProperty("display", "none", "important");
        el.style.setProperty("opacity", "0", "important");
        el.style.setProperty("pointer-events", "none", "important");
      } else if (!shroudTracked && !shroudKeepOriginal) {
        shroudTracked = el;
      }
    }
    if (shroudTracked && !probe.shroudDone && !shroudTracked.isConnected) {
      shroudTracked = null;
      probe.shroudDone = true;
      shroudNote("boot-done");
    }
  };
  if (!shroudKeepOriginal && !shroudHideAll) {
    try {
      new MutationObserver(watchShroud).observe(doc.documentElement || doc, { childList: true, subtree: true });
      watchShroud();
    } catch (e) {}
  }
  // 诊断：记录 URL 变化（路由切换可能让桌面壳组件重挂载，是 shroud 复现的嫌疑来源）。
  probe.urlEvents = [];
  try {
    var hist = window.history;
    ["pushState", "replaceState"].forEach(function (name) {
      var orig = hist[name];
      if (typeof orig !== "function" || orig.__noriUrlPatched) return;
      var wrapped = function () {
        var res = orig.apply(this, arguments);
        if (probe.urlEvents.length > 40) probe.urlEvents.shift();
        probe.urlEvents.push({ at: Math.round(performance.now()), how: name, path: location.pathname + location.search + location.hash });
        return res;
      };
      wrapped.__noriUrlPatched = true;
      hist[name] = wrapped;
    });
    window.addEventListener("popstate", function () {
      if (probe.urlEvents.length > 40) probe.urlEvents.shift();
      probe.urlEvents.push({ at: Math.round(performance.now()), how: "popstate", path: location.pathname + location.search + location.hash });
    });
  } catch (e) {}
  // v8（2026-12-27）：背景黑条根因修法。three 的背景 shader（BACKGROUND_SHADER，打包在
  // NormalApp-Cn6agT0F.js 的 JSON.parse 材质定义里）有一行：
  //   color += vec3(0.1,0.2,0.25) * pow(shimmer(uv,time),4.0) * surfaceMask * 0.4 * auroraAmt;
  // shimmer() 值域约 [-0.45,1.45]，shimmer<0 的 x 区段即 pow(负底数,4.0) —— GLSL 未定义。
  // NVIDIA OpenGL 驱动把它算成 NaN，NaN*0 仍是 NaN，一路传到 gl_FragColor，写入帧缓冲钳成
  // (0,0,0,1)：屏幕上一条竖直纯黑带，随 time 漂移、变宽、缩小、消失（探针 trace 证据：
  // bg draw 之后的该点 lum=0 a=255，参考点 24）。补丁把底数钳到 >=0，数学等价且不再 NaN。
  // 默认生效；传 ?renderprobe=shimmer-raw 回退原样对照。
  probe.shimmerPatched = 0;
  if (tokens.indexOf("shimmer-raw") < 0) {
    try {
      var SHIMMER_FROM = "pow(shimmer(uv, time), 4.0)";
      var SHIMMER_TO = "pow(max(shimmer(uv, time), 0.0), 4.0)";
      var patchShimmerSource = function (src) {
        var s = String(src);
        if (s.indexOf(SHIMMER_FROM) < 0) return s;
        probe.shimmerPatched++;
        return s.split(SHIMMER_FROM).join(SHIMMER_TO);
      };
      var installShimmerPatch = function (proto) {
        if (!proto || proto.__noriShimmerPatched) return;
        var origShaderSource = proto.shaderSource;
        if (typeof origShaderSource !== "function") return;
        proto.shaderSource = function (shader, src) {
          var out = src;
          try { out = patchShimmerSource(src); } catch (e) {}
          return origShaderSource.call(this, shader, out);
        };
        proto.__noriShimmerPatched = true;
      };
      installShimmerPatch(window.WebGLRenderingContext && window.WebGLRenderingContext.prototype);
      installShimmerPatch(window.WebGL2RenderingContext && window.WebGL2RenderingContext.prototype);
    } catch (e) {}
  }
  // 算力上报补丁（不依赖 renderprobe 模式；Q67 二次修 2026-12-31）：前端 idle.sync 只带
  // 本局最高算力 maxComputeThisRun —— 它会从浏览器 localStorage（idle.run:<世界id>）继承
  // 旧账号/旧局的高值，而当前算力可能只有 2。后端拿高值会误判「首次抵达上限」（弹
  // 《一些发现，关于算力上限》）并按阈值误解锁归档区。这里在原帧 payload 里补一个
  // compute = window.idle.state().state.compute（当前算力），后端据此判上限与恢复阈值。
  try {
    if (window.WebSocket && !window.WebSocket.__noriIdlePatch) {
      var idleSend0 = window.WebSocket.prototype.send;
      if (typeof idleSend0 === "function") {
        window.WebSocket.prototype.send = function (data) {
          try {
            if (typeof data === "string" && data.indexOf("idle.sync") >= 0 && data.length < 20000) {
              var ij = JSON.parse(data);
              var ip = ij && ij.payload;
              if (ip && ip.channel === "manifold.command.request" && ip.payload
                  && ip.payload.command === "idle.sync" && ip.payload.payload
                  && window.idle && typeof window.idle.state === "function") {
                var ist = window.idle.state();
                var icompute = ist && ist.state ? ist.state.compute : undefined;
                if (typeof icompute === "number" && isFinite(icompute)) {
                  ip.payload.payload.compute = icompute;
                  data = JSON.stringify(ij);
                }
              }
            }
          } catch (e) {}
          return arguments.length > 1 ? idleSend0.apply(this, arguments) : idleSend0.call(this, data);
        };
        window.WebSocket.__noriIdlePatch = true;
      }
    }
  } catch (e) {}

  if (!tokens.length) {
    return;
  }
  if (root) {
    root.setAttribute("data-renderprobe", tokens.join(" "));
  }

  var css = [];
  if (tokens.indexOf("no-bf") >= 0) {
    css.push("*, *::before, *::after { -webkit-backdrop-filter: none !important; backdrop-filter: none !important; }");
  }
  if (tokens.indexOf("no-bf-inline") >= 0) {
    css.push("[style*='backdrop-filter'] { -webkit-backdrop-filter: none !important; backdrop-filter: none !important; }");
  }
  if (tokens.indexOf("no-shroud") >= 0) {
    css.push("div.fixed.inset-0.bg-zinc-950 { display: none !important; }");
  }
  if (css.length) {
    var style = doc.createElement("style");
    style.id = "nori-render-probe-style";
    style.textContent = css.join("\n");
    (doc.head || root || doc).appendChild(style);
  }

  if (tokens.indexOf("diag") >= 0) {
    probe.bootedAt = Date.now();
    probe.bootCount = 1;
    probe.previousBootAt = null;
    probe.sincePreviousBootMs = null;
    try {
      var bootKey = "nori.renderprobe.boot";
      var prev = JSON.parse(sessionStorage.getItem(bootKey) || "null");
      if (prev && typeof prev.at === "number") {
        probe.bootCount = (prev.count || 1) + 1;
        probe.previousBootAt = prev.at;
        probe.sincePreviousBootMs = Math.max(0, probe.bootedAt - prev.at);
      }
      sessionStorage.setItem(bootKey, JSON.stringify({ at: probe.bootedAt, count: probe.bootCount }));
    } catch (e) {}

    var longFrames = [];
    probe.longFrames = longFrames;
    probe.contextLost = [];
    probe.errors = [];
    probe.rejections = [];
    probe.canvasAdded = 0;
    probe.canvasRemoved = 0;
    probe.canvasEvents = [];
    probe.contexts = [];
    probe.marks = [];
    probe.mark = function (label) {
      var at = Math.round(performance.now());
      var cs = Array.prototype.slice.call(doc.querySelectorAll("canvas")).slice(0, 20).map(function (c) {
        return { cls: String(c.className || "").slice(0, 80), w: c.width, h: c.height };
      });
      var mid = doc.elementsFromPoint ? doc.elementsFromPoint(Math.floor(innerWidth / 2), Math.floor(innerHeight / 2)).slice(0, 6).map(function (el) {
        return el.tagName + "." + String(el.className || "").slice(0, 60);
      }) : [];
      probe.marks.push({ label: label || "", at: at, canvasCount: cs.length, canvases: cs, midStack: mid });
      if (probe.marks.length > 20) probe.marks.shift();
      console.info("[renderprobe] mark", probe.marks[probe.marks.length - 1]);
    };

    // ---- v9（2026-12-27）：dock 安装进度条 + 事实时序观测（排查 system.repair 修复进度条缺失） ----
    probe.factEvents = [];
    probe.dockEvents = [];
    probe.dockScans = 0;
    probe.dockScanErr = "";
    probe.dockAnims = [];
    probe.factPush = function (ev) {
      probe.factEvents.push(ev);
      if (probe.factEvents.length > 120) probe.factEvents.shift();
      console.info("[renderprobe] fact", ev);
    };
    // 观察 WebSocket：收帧里的事实事件（factEmitted / facts 快照）、发帧里的 client.emitFact。
    try {
      var WS0 = window.WebSocket;
      if (WS0 && !WS0.__noriFactPatched) {
        var WS = function (url, protocols) {
          var ws = protocols === undefined ? new WS0(url) : new WS0(url, protocols);
          try {
            ws.addEventListener("message", function (ev) {
              try {
                var s = typeof ev.data === "string" ? ev.data : "";
                if (!s || s.length > 200000) return;
                if (s.indexOf("fact") < 0 && s.indexOf("system.repaired") < 0 && s.indexOf("mail.help.read") < 0) return;
                var at = Math.round(performance.now());
                var j = JSON.parse(s);
                var out = { at: at, dir: "in", type: String(j.type || j.kind || "").slice(0, 40) };
                var found = [];
                var tr = j.transition || (j.message && j.message.transition) || null;
                if (tr && tr.events) {
                  for (var i = 0; i < tr.events.length && i < 40; i++) {
                    var e2 = tr.events[i];
                    if (e2 && /fact/i.test(String(e2.type || ""))) found.push(String(e2.type) + ":" + String(e2.fact || ""));
                  }
                }
                if (j.facts && j.facts.length !== undefined) {
                  found.push("facts:" + (Array.isArray(j.facts) ? j.facts.length : typeof j.facts));
                  if (Array.isArray(j.facts)) {
                    if (j.facts.indexOf("system.repaired") >= 0) found.push("has:system.repaired");
                    if (j.facts.indexOf("mail.help.read") >= 0) found.push("has:mail.help.read");
                  }
                }
                for (var k in j) {
                  if (k === "fact" || k === "factId") found.push(k + "=" + String(j[k]));
                }
                if (found.length) {
                  out.ev = found.slice(0, 10);
                  probe.factPush(out);
                }
              } catch (e) {}
            });
            var send0 = ws.send;
            ws.send = function (data) {
              try {
                if (typeof data === "string" && data.indexOf("emitFact") >= 0) {
                  var j = JSON.parse(data);
                  var fid = (j.cmd && (j.cmd.factId || j.cmd.fact)) || j.factId || "";
                  probe.factPush({ at: Math.round(performance.now()), dir: "out", type: String(j.type || "").slice(0, 40), ev: ["emitFact:" + String(fid)] });
                }
              } catch (e) {}
              return send0.apply(this, arguments);
            };
          } catch (e) {}
          return ws;
        };
        WS.prototype = WS0.prototype;
        ["CONNECTING", "OPEN", "CLOSING", "CLOSED"].forEach(function (k) { try { WS[k] = WS0[k]; } catch (e) {} });
        WS.__noriFactPatched = true;
        window.WebSocket = WS;
      }
    } catch (e) {}
    // 观察 dock 上安装态：进度条 div[class*="bottom-[12%]"] 与下载角标 svg[class*="text-amber-400"]。
    var dockLastKey = "";
    var dockScan = function (at) {
      probe.dockScans++;
      try {
        var bars = doc.querySelectorAll('div[class*="bottom-[12%]"]');
        var items = [];
        for (var i = 0; i < bars.length && i < 12; i++) {
          var b = bars[i];
          var cs = getComputedStyle(b);
          var inner = b.firstElementChild;
          var op = parseFloat(cs.opacity || "1");
          items.push({
            op: Math.round(op * 100) / 100,
            vis: cs.display !== "none" && cs.visibility !== "hidden" && op > 0.01,
            w: inner ? Math.round(inner.getBoundingClientRect().width) : -1,
            bw: Math.round(b.getBoundingClientRect().width)
          });
        }
        var dots = doc.querySelectorAll('svg[class*="text-amber-400"]');
        var dotsVisible = 0;
        for (var d = 0; d < dots.length && d < 12; d++) {
          var pr = dots[d].parentElement;
          var pcs = pr ? getComputedStyle(pr) : null;
          if (pcs && parseFloat(pcs.opacity || "1") > 0.01) dotsVisible++;
        }
        var key = JSON.stringify(items.map(function (o) { return (o.vis ? 1 : 0) + ":" + o.w + ":" + o.op; })) + "|" + dotsVisible;
        if (key !== dockLastKey) {
          dockLastKey = key;
          probe.dockEvents.push({ at: at, bars: items, dots: dotsVisible });
          if (probe.dockEvents.length > 80) probe.dockEvents.shift();
        }
      } catch (e) {
        probe.dockScanErr = String(e).slice(0, 140);
      }
    };
    // 记录 dock 弹跳等 WAAPI 动画（desktop-dock.tsx 的 slotRef.current.animate）。
    try {
      var anim0 = window.Element && Element.prototype && Element.prototype.animate;
      if (typeof anim0 === "function" && !anim0.__noriAnimPatched) {
        var animWrapped = function (kf, opts) {
          try {
            var dur = opts && typeof opts === "object" ? Number(opts.duration) : NaN;
            if (isFinite(dur) && dur > 0) {
              var el = this;
              var cls = String(el.className && el.className.baseVal !== undefined ? el.className.baseVal : el.className || "").slice(0, 80);
              var rc = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
              probe.dockAnims.push({ at: Math.round(performance.now()), dur: Math.round(dur), tag: el.tagName, cls: cls, top: rc ? Math.round(rc.top) : -1, h: rc ? Math.round(rc.height) : -1, bot: rc ? Math.round(rc.bottom) : -1, nearBottom: rc ? rc.bottom > innerHeight - 180 : false });
              if (probe.dockAnims.length > 60) probe.dockAnims.shift();
            }
          } catch (e) {}
          return anim0.apply(this, arguments);
        };
        animWrapped.__noriAnimPatched = true;
        Element.prototype.animate = animWrapped;
      }
    } catch (e) {}
    // ---- v3（2026-12-27）：全屏覆盖层检测 + 自动上报 ----
    probe.coverEvents = [];
    probe.rootRebuilds = [];
    var covers = [];
    var MAX_COVERS = 12;
    var frameNo = 0;
    var elDesc = function (el) {
      var cs = null, r = null;
      try { cs = getComputedStyle(el); } catch (e) {}
      try { r = el.getBoundingClientRect(); } catch (e) {}
      var bg = cs ? cs.backgroundColor || "" : "";
      var dark = false;
      var mm = /rgba?\(([^)]+)\)/.exec(bg);
      if (mm) {
        var pp = mm[1].split(",").map(Number);
        var aa = pp.length > 3 ? pp[3] : 1;
        var lum = 0.2126 * pp[0] + 0.7152 * pp[1] + 0.0722 * pp[2];
        dark = aa > 0.25 && lum < 70;
      }
      return {
        tag: el.tagName,
        cls: String(el.className || "").slice(0, 120),
        id: el.id || "",
        pos: cs ? cs.position : "",
        z: cs ? cs.zIndex : "",
        bg: bg,
        bgi: cs ? String(cs.backgroundImage || "").slice(0, 80) : "",
        bf: cs ? String(cs.backdropFilter || cs.webkitBackdropFilter || "") : "",
        op: cs ? cs.opacity : "",
        vis: cs ? cs.visibility : "",
        disp: cs ? cs.display : "",
        w: r ? Math.round(r.width) : 0,
        h: r ? Math.round(r.height) : 0,
        dark: dark,
        src: el.tagName === "IFRAME" ? String(el.getAttribute("src") || "").slice(0, 100) : undefined
      };
    };
    var isCover = function (el) {
      if (!el || el.nodeType !== 1) return false;
      var t = el.tagName;
      if (t !== "DIV" && t !== "SECTION" && t !== "MAIN" && t !== "CANVAS" && t !== "IFRAME" && t !== "VIDEO" && t !== "IMG") return false;
      var r;
      try { r = el.getBoundingClientRect(); } catch (e) { return false; }
      if (!r || r.width < innerWidth * 0.85 || r.height < innerHeight * 0.85) return false;
      try {
        var cs = getComputedStyle(el);
        if (cs.display === "none" || cs.visibility === "hidden") return false;
      } catch (e) { return false; }
      return true;
    };
    var pushCover = function (el, how, at) {
      if (!isCover(el)) return;
      for (var i = 0; i < covers.length; i++) if (covers[i].el === el) return;
      var c = { el: el, at: at, desc: elDesc(el), sig: "" };
      covers.push(c);
      if (covers.length > MAX_COVERS) covers.shift();
      probe.coverEvents.push({ at: at, op: "enter", how: how, d: c.desc });
      if (probe.coverEvents.length > 200) probe.coverEvents.shift();
    };
    var tickCovers = function () {
      for (var i = covers.length - 1; i >= 0; i--) {
        var c = covers[i], el = c.el, now = Math.round(performance.now());
        if (!el || el.isConnected === false || !document.contains(el)) {
          probe.coverEvents.push({ at: now, op: "leave", d: c.desc, lifeMs: Math.max(0, now - c.at) });
          covers.splice(i, 1);
          continue;
        }
        var sig = "";
        try {
          var cs = getComputedStyle(el);
          sig = cs.opacity + "|" + cs.visibility + "|" + cs.display + "|" + cs.zIndex;
        } catch (e) {}
        if (!c.sig) { c.sig = sig; continue; }
        if (sig !== c.sig) {
          probe.coverEvents.push({ at: now, op: "change", from: c.sig, to: sig, d: c.desc });
          c.sig = sig;
          if (probe.coverEvents.length > 200) probe.coverEvents.shift();
        }
      }
    };
    var scanNode = function (node, how) {
      if (!node || node.nodeType !== 1 || !node.tagName) return;
      var at = Math.round(performance.now());
      pushCover(node, how, at);
      var n = node.getElementsByTagName ? node.getElementsByTagName("*").length : 0;
      if (n > 300 || !node.querySelectorAll) return;
      var all = node.querySelectorAll("div,section,main,canvas,iframe,video,img");
      for (var i = 0; i < all.length; i++) pushCover(all[i], how, at);
    };
    // ---- v4（2026-12-27）：半透明黑条检测（DOM 横列扫描 + WebGL 像素采样） ----
    probe.barEvents = [];
    probe.barLast = null;
    probe.barScans = 0;
    probe.barScanErr = "";
    var GL_CTXS = [];
    var lastBarScan = 0;
    // v7（2026-12-27）：逐 draw 归因。按 shader 源码特征给 program 打 tag，在暗带帧里每次
    // draw 之前读暗带中心 1x1 像素，看像素在哪一层 draw 之后变黑，定位是哪层画的。
    var GL_TRACE = null;
    var GL_TRACE_PENDING = null;
    var CUR_TAG = new WeakMap();
    var SHADER_SRC = new WeakMap();
    var PROG_SHADERS = new WeakMap();
    var PROG_TAG = new WeakMap();
    var traceBuf = new Uint8Array(4);
    var shaderTag = function (src) {
      if (!src) return "other";
      if (src.indexOf("silhouetteMap") >= 0) return "shadow";
      if (src.indexOf("causticEffect") >= 0) return "grid";
      if (src.indexOf("auroraIntensity") >= 0) return "bg";
      if (src.indexOf("bokehColor") >= 0) return "bokeh";
      if (src.indexOf("particleGlow") >= 0) return "particles";
      if (src.indexOf("live2DMap") >= 0 || src.indexOf("uNoriRim") >= 0 || src.indexOf("uGlyphActive") >= 0) return "model";
      if (src.indexOf("aBornAt") >= 0 || src.indexOf("vSeed") >= 0) return "drain";
      if (src.indexOf("uColLo") >= 0 || src.indexOf("uRise") >= 0) return "wake";
      if (src.indexOf("gl_PointCoord") >= 0) return "points";
      return "other";
    };
    var traceDraw = function (gl, op) {
      if (!GL_TRACE || GL_TRACE.gl !== gl || GL_TRACE.left <= 0) return;
      var lum = -1, a = 0, rlum = -1;
      try {
        gl.readPixels(GL_TRACE.x, GL_TRACE.y, 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, traceBuf);
        lum = Math.round(0.2126 * traceBuf[0] + 0.7152 * traceBuf[1] + 0.0722 * traceBuf[2]);
        a = traceBuf[3];
      } catch (e) { lum = -2; }
      // v7.1：同时在暗带外 400px 的参考点读一个像素；若参考点也为 0，说明是读取时机/绑定问题，
      // 而不是像素真的黑（03:53 那轮所有 draw 前后都读 0，与同一行其他列 lum≈20 矛盾）。
      try {
        var rx = (GL_TRACE.x + 400) % gl.drawingBufferWidth;
        gl.readPixels(rx, GL_TRACE.y, 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, traceBuf);
        rlum = Math.round(0.2126 * traceBuf[0] + 0.7152 * traceBuf[1] + 0.0722 * traceBuf[2]);
      } catch (e) { rlum = -2; }
      var fb = 0, vp = null;
      try { fb = gl.getParameter(gl.FRAMEBUFFER_BINDING) ? 1 : 0; vp = gl.getParameter(gl.VIEWPORT); } catch (e) {}
      GL_TRACE.log.push({ tag: CUR_TAG.get(gl) || "?", op: op, lum: lum, a: a, ref: rlum, fb: fb, vp: vp ? [vp[0], vp[1], vp[2], vp[3]] : null });
      if (GL_TRACE.log.length > 160) GL_TRACE.log.splice(0, 60);
    };
    var installGlTraceHooks = function (proto) {
      if (!proto || proto.__noriTrace) return;
      try { proto.__noriTrace = true; } catch (e) { return; }
      var ss = proto.shaderSource;
      if (ss) proto.shaderSource = function (sh, src) { try { SHADER_SRC.set(sh, String(src)); } catch (e) {} return ss.apply(this, arguments); };
      var at = proto.attachShader;
      if (at) proto.attachShader = function (p, sh) { try { var arr = PROG_SHADERS.get(p) || []; if (arr.length < 8) arr.push(sh); PROG_SHADERS.set(p, arr); } catch (e) {} return at.apply(this, arguments); };
      var lp = proto.linkProgram;
      if (lp) proto.linkProgram = function (p) {
        var r = lp.apply(this, arguments);
        try {
          var arr = PROG_SHADERS.get(p) || [], tag = "other";
          for (var i = 0; i < arr.length; i++) { var tg = shaderTag(SHADER_SRC.get(arr[i])); if (tg !== "other") { tag = tg; break; } }
          PROG_TAG.set(p, tag);
          if (tag === "other") {
            probe.unknownShaders = probe.unknownShaders || [];
            if (probe.unknownShaders.length < 12) {
              var fr = "";
              for (var qi = 0; qi < arr.length && !fr; qi++) {
                var sr = SHADER_SRC.get(arr[qi]) || "";
                if (sr.indexOf("gl_FragColor") >= 0 || sr.indexOf("out vec4") >= 0) fr = sr.slice(0, 120);
              }
              if (fr) probe.unknownShaders.push(fr.replace(/\s+/g, " "));
            }
          }
        } catch (e) {}
        return r;
      };
      var up = proto.useProgram;
      if (up) proto.useProgram = function (p) { try { CUR_TAG.set(this, p ? (PROG_TAG.get(p) || "other") : "(none)"); } catch (e) {} return up.apply(this, arguments); };
      var da = proto.drawArrays;
      if (da) proto.drawArrays = function () { try { traceDraw(this, "drawArrays"); } catch (e) {} return da.apply(this, arguments); };
      var de = proto.drawElements;
      if (de) proto.drawElements = function () { try { traceDraw(this, "drawElements"); } catch (e) {} return de.apply(this, arguments); };
    };
    var barColorCtx = null;
    var barSeen = {};
    var normColor = function (s) {
      if (!s || s === "transparent") return null;
      try {
        if (!barColorCtx) {
          var cc = doc.createElement("canvas");
          cc.width = 1;
          cc.height = 1;
          barColorCtx = cc.getContext("2d", { willReadFrequently: true });
        }
        barColorCtx.fillStyle = "#000000";
        barColorCtx.fillStyle = s;
        var v = String(barColorCtx.fillStyle);
        var r = 0, g = 0, b = 0, a = 1, m;
        if (v.charAt(0) === "#") {
          r = parseInt(v.substr(1, 2), 16);
          g = parseInt(v.substr(3, 2), 16);
          b = parseInt(v.substr(5, 2), 16);
          if (v.length === 9) a = parseInt(v.substr(7, 2), 16) / 255;
        } else if ((m = /rgba?\(([^)]+)\)/.exec(v))) {
          var p = m[1].split(",").map(Number);
          r = p[0]; g = p[1]; b = p[2]; a = p.length > 3 ? p[3] : 1;
        } else {
          return null;
        }
        if (isNaN(r) || isNaN(g) || isNaN(b) || isNaN(a)) return null;
        var lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        return { r: r, g: g, b: b, a: a, lum: Math.round(lum), dark: lum < 80, str: v };
      } catch (e) { return null; }
    };
    var barPush = function (ev, key, force) {
      var now = Date.now();
      var k = key || ev.src;
      if (!force && barSeen[k] && now - barSeen[k] < 20000) { probe.barLast = ev; return; }
      barSeen[k] = now;
      probe.barLast = ev;
      probe.barEvents.push(ev);
      if (probe.barEvents.length > 80) probe.barEvents.shift();
    };
    // v6（2026-12-27）：每帧自动采样（用户要求：热键来不及按就自动采）+ 暗带时间线 +
    // 发现暗带自动上报（节流 3s），这样黑条"出现→变宽+移动→缩小消失"的全过程都能采到。
    probe.barTimeline = [];
    var barTlSeen = {};
    var barTimelineAdd = function (ev, key) {
      var now = Date.now();
      var k = key || ev.src;
      if (barTlSeen[k] && now - barTlSeen[k] < 250) return;
      barTlSeen[k] = now;
      probe.barTimeline.push(ev);
      if (probe.barTimeline.length > 400) probe.barTimeline.shift();
    };
    var lastBarReport = 0;
    var barAutoReport = function () {
      var now = Date.now();
      if (now - lastBarReport < 3000) return;
      lastBarReport = now;
      try { if (probe.push) probe.push("bar"); } catch (e) {}
    };
    var glReadBuf = new Uint8Array(4);
    var barScan = function (at, force, rowsArg, glOnly) {
      var W = innerWidth, H = innerHeight;
      var rows = rowsArg || [0.32, 0.62];
      var cols = 37;
      var i, ri, ci, k;
      var glStart = 0, glEnd = GL_CTXS.length;
      var domHits = {};
      if (!glOnly) for (ci = 0; ci < cols; ci++) {
        var x = Math.round((ci + 0.5) * W / cols);
        for (ri = 0; ri < rows.length; ri++) {
          var y = Math.round(rows[ri] * H);
          var els = doc.elementsFromPoint ? doc.elementsFromPoint(x, y) : [];
          for (k = 0; k < els.length && k < 8; k++) {
            var el = els[k];
            if (!el || el.nodeType !== 1) continue;
            var cs = null;
            try { cs = getComputedStyle(el); } catch (e) { continue; }
            var c = normColor(cs.backgroundColor);
            if (!c || c.a < 0.06 || !c.dark) continue;
            var rr = el.getBoundingClientRect();
            if (rr.width < W * 0.02 || rr.width > W * 0.5 || rr.height < H * 0.25) continue;
            var key = el.tagName + "." + String(el.className || "").slice(0, 40);
            if (!domHits[key]) domHits[key] = { x0: x, x1: x, y: y, el: el, color: c, count: 0 };
            domHits[key].x1 = x;
            domHits[key].y = y;
            domHits[key].count++;
            domHits[key].color = c;
          }
        }
      }
      for (var hk in domHits) {
        var h = domHits[hk];
        if (h.count >= 2) {
          barPush({ at: at, src: "dom", x0: h.x0, x1: h.x1, w: h.x1 - h.x0, y: h.y, count: h.count, color: h.color.str, a: Math.round(h.color.a * 100) / 100, el: elDesc(h.el) }, "dom:" + hk + ":" + h.color.str);
        }
      }
      // v6：每帧采样时只读一个 GL 画布（按帧轮转），避免每帧对 3 个画布同步 readPixels 拖慢页面。
      if (glOnly && GL_CTXS.length > 1) {
        glStart = frameNo % GL_CTXS.length;
        glEnd = glStart + 1;
      }
      // WebGL 画布像素采样（读默认 framebuffer，仅在未绑离屏 target 时）
      // v5（2026-12-27）：three 背景本身是深蓝，绝对阈值判不出黑条 → 每行取 37 列亮度算中位数，
      // 比中位数低 20% 且至少低 8 的连续列判为暗条（半透明黑层，K8）。
      for (i = glStart; i < glEnd; i++) {
        var ctx = GL_CTXS[i];
        var gl = ctx.gl, cv = ctx.canvas;
        if (!gl || !cv || !cv.isConnected || gl.isContextLost()) continue;
        if (cv.width < 100 || cv.height < 100) continue;
        var fb = null;
        try { fb = gl.getParameter(gl.FRAMEBUFFER_BINDING); } catch (e) { continue; }
        if (fb) continue;
        var w = gl.drawingBufferWidth, h2 = gl.drawingBufferHeight;
        if (w < 50 || h2 < 50) continue;
        ctx.scans = (ctx.scans || 0) + 1;
        var runs = [], nonZero = 0, sampleRows = [];
        for (ri = 0; ri < rows.length; ri++) {
          var gy = Math.round((1 - rows[ri]) * h2);
          var lums = [], alphas = [], xs = [];
          // v5.1（2026-12-27）：整行一次 readPixels（原来每列 1 次同步读，37 次/行会拖慢页面且可能读空）
          var rowBuf = null;
          try { rowBuf = new Uint8Array(w * 4); gl.readPixels(0, gy, w, 1, gl.RGBA, gl.UNSIGNED_BYTE, rowBuf); } catch (e) { rowBuf = null; ctx.err = String(e).slice(0, 120); }
          for (ci = 0; ci < cols; ci++) {
            var gx = Math.round((ci + 0.5) * w / cols);
            var pr = 0, pg = 0, pb = 0, pa = 0;
            if (rowBuf) { var off = gx * 4; pr = rowBuf[off]; pg = rowBuf[off + 1]; pb = rowBuf[off + 2]; pa = rowBuf[off + 3]; }
            if (pa > 0) nonZero++;
            lums.push(Math.round(0.2126 * pr + 0.7152 * pg + 0.0722 * pb));
            alphas.push(pa);
            xs.push(gx);
          }
          var sorted = lums.slice().sort(function (a, b) { return a - b; });
          var med = sorted[Math.floor(sorted.length / 2)];
          var thr = Math.min(med - 8, med * 0.8);
          var cur = null;
          for (ci = 0; ci < cols; ci++) {
            var dark = alphas[ci] > 10 && lums[ci] <= thr;
            if (dark) {
              if (!cur) cur = { x0: xs[ci], x1: xs[ci], ri: ri, gy: gy, min: lums[ci], med: med, a: alphas[ci] };
              cur.x1 = xs[ci];
              if (lums[ci] < cur.min) cur.min = lums[ci];
              if (alphas[ci] > cur.a) cur.a = alphas[ci];
            } else if (cur) { runs.push(cur); cur = null; }
          }
          if (cur) runs.push(cur);
          sampleRows.push({ ri: ri, y: gy, med: med, thr: Math.round(thr), lum: lums });
        }
        ctx.nonZero = nonZero;
        ctx.lastRows = sampleRows;
        for (k = 0; k < runs.length; k++) {
          var rn = runs[k];
          if (rn.x1 - rn.x0 < w * 0.015) continue;
          ctx.hits = (ctx.hits || 0) + 1;
          var gev = { at: at, src: "gl", canvas: ctx.cls + " " + w + "x" + h2, x0: rn.x0, x1: rn.x1, w: rn.x1 - rn.x0, ri: rn.ri, lum: rn.min, med: rn.med, a: rn.a, nonZero: nonZero, dw: w, dh: h2 };
          barPush(gev, "gl:" + w + "x" + h2 + ":" + Math.round(rn.x0 / 16), force);
          barTimelineAdd(gev, "tl:" + w + "x" + h2 + ":" + rn.ri + ":" + Math.round(rn.x0 / 24) + ":" + Math.round((rn.x1 - rn.x0) / 24));
          barAutoReport();
          // v7：暗带出现 → 下一帧开始逐 draw 归因（6s 冷却）
          if (!GL_TRACE && !GL_TRACE_PENDING && !(probe._lastTraceAt && at - probe._lastTraceAt < 6000)) {
            probe._lastTraceAt = at;
            GL_TRACE_PENDING = { gl: gl, x: Math.min(w - 1, Math.max(0, Math.round((rn.x0 + rn.x1) / 2))), y: rn.gy, at: at, src: ctx.cls };
          }
        }
      }
    };
    var pushProbe = function (note) {
      try {
        if (!probe.json) return;
        var body = JSON.stringify(probe.json());
        if (note) body = body.slice(0, -1) + ',"note":' + JSON.stringify(String(note)) + "}";
        var nowMs = Date.now();
        if (!note && probe._lastPushAt && nowMs - probe._lastPushAt < 1500) return;
        probe._lastPushAt = nowMs;
        var sent = false;
        if (navigator.sendBeacon) {
          try { sent = navigator.sendBeacon("/api/renderprobe", new Blob([body], { type: "application/json" })); } catch (e) {}
        }
        if (!sent && window.fetch) {
          fetch("/api/renderprobe", { method: "POST", headers: { "Content-Type": "application/json" }, body: body, keepalive: true }).catch(function () {});
        }
      } catch (e) {}
    };
    probe.push = pushProbe;
    setInterval(function () { pushProbe("auto"); }, 8000);
    doc.addEventListener("visibilitychange", function () {
      if (doc.visibilityState === "hidden") pushProbe("hidden");
    });

    try {
      var origGetContext = HTMLCanvasElement.prototype.getContext;
      HTMLCanvasElement.prototype.getContext = function (type, attrs) {
        // v6.1（2026-12-27）：diag 模式下给 WebGL 上下文强制 preserveDrawingBuffer:true。
        // 否则 three 渲染完当前帧后绘制缓冲立即被交换，微任务里 readPixels 读到的是全 0
        // （03:45 那轮主画布 37 列 lum 全 0、nonZero 0 就是这个原因）。保留缓冲后任意时刻
        // 读到的都是上一帧真实内容，暗条/暗带才能采到。
        var forceBuf = tokens.indexOf("diag") >= 0 && /webgl/.test(String(type));
        var ctx = forceBuf
          ? origGetContext.call(this, type, attrs ? Object.assign({}, attrs, { preserveDrawingBuffer: true }) : { preserveDrawingBuffer: true })
          : origGetContext.apply(this, arguments);
        try {
          if (probe.contexts.length < 120 && /webgl|2d/.test(String(type))) {
            var st = "";
            try { st = (new Error()).stack.split("\n").slice(2, 5).map(function (l) { return l.trim().slice(0, 140); }).join(" | "); } catch (e) {}
            probe.contexts.push({ at: Math.round(performance.now()), type: String(type), w: this.width, h: this.height, cls: String(this.className || "").slice(0, 60), ok: !!ctx, stack: st });
          }
          if (ctx && /webgl/.test(String(type)) && GL_CTXS.length < 8) {
            var known = false;
            for (var gi = 0; gi < GL_CTXS.length; gi++) { if (GL_CTXS[gi].canvas === this) { known = true; break; } }
            if (!known) GL_CTXS.push({ gl: ctx, canvas: this, cls: String(this.className || "").slice(0, 60) || "(canvas)", nonZero: 0, scans: 0, hits: 0 });
          }
        } catch (e) {}
        return ctx;
      };
    } catch (e) {}
    try {
      installGlTraceHooks(window.WebGLRenderingContext && window.WebGLRenderingContext.prototype);
      installGlTraceHooks(window.WebGL2RenderingContext && window.WebGL2RenderingContext.prototype);
    } catch (e) {}
    // 热键（2026-12-27 用户指定）：Ctrl+Shift+F 记录标记并立即上报；旧的 Ctrl+Shift+Alt+M/P 保留备用。
    window.addEventListener("keydown", function (ev) {
      if (ev.ctrlKey && ev.shiftKey && !ev.altKey && (ev.key === "f" || ev.key === "F")) {
        probe.mark("hotkey");
        try { barScan(Math.round(performance.now()), true); } catch (e2) {}
        pushProbe("mark");
        return;
      }
      if (ev.ctrlKey && ev.shiftKey && ev.altKey) {
        if (ev.key === "m" || ev.key === "M") {
          probe.mark("hotkey");
          pushProbe("mark");
        } else if (ev.key === "p" || ev.key === "P") {
          pushProbe("manual");
        }
      }
    }, true);
    var last = 0;
    var tick = function (t) {
      if (last && t - last > 60) {
        longFrames.push({ at: Math.round(t), ms: Math.round(t - last) });
        if (longFrames.length > 300) {
          longFrames.shift();
        }
      }
      last = t;
      // v7：逐 draw 归因的状态机（每帧推进一次）
      if (GL_TRACE_PENDING && !GL_TRACE) {
        GL_TRACE = { gl: GL_TRACE_PENDING.gl, x: GL_TRACE_PENDING.x, y: GL_TRACE_PENDING.y, left: 4, at: GL_TRACE_PENDING.at, log: [] };
        GL_TRACE_PENDING = null;
      } else if (GL_TRACE) {
        GL_TRACE.left -= 1;
        if (GL_TRACE.left <= 0) {
          try {
            probe.traceLogs = probe.traceLogs || [];
            probe.traceLogs.push({ at: GL_TRACE.at, x: GL_TRACE.x, y: GL_TRACE.y, log: GL_TRACE.log.slice(-80) });
            if (probe.traceLogs.length > 6) probe.traceLogs.shift();
          } catch (e) {}
          GL_TRACE = null;
        }
      }
      // 每两帧：检查已知覆盖层的状态变化，并用屏幕中心点命中元素兜底抓新出现的全屏层。
      frameNo++;
      if ((frameNo & 1) === 0) {
        tickCovers();
        try {
          var midEls = doc.elementsFromPoint ? doc.elementsFromPoint(Math.floor(innerWidth / 2), Math.floor(innerHeight / 2)) : [];
          for (var mi = 0; mi < midEls.length && mi < 8; mi++) {
            pushCover(midEls[mi], "mid", Math.round(performance.now()));
          }
        } catch (e) {}
        // v6（2026-12-27）：每帧自动采样（两行交替，glOnly 只读一个 GL 画布），热键来不及按也能抓到黑条。
        // 放在微任务里：微任务在 rAF 回调（three 的 render）之后、合成之前运行，readPixels 才读得到内容
        // （preserveDrawingBuffer=false 时在 rAF 之前读只能读到已被清空的 0）。
        var scanRow = (frameNo & 1) === 0 ? [0.32] : [0.62];
        Promise.resolve().then(function () {
          probe.barScans++;
          try { barScan(Math.round(t), false, scanRow, true); } catch (e) { probe.barScanErr = String(e).slice(0, 140); }
        });
        if (t - lastBarScan > 450) {
          lastBarScan = t;
          try { dockScan(Math.round(t)); } catch (e) {}
          // 450ms 一次的全量扫描：DOM 横列扫描 + WebGL 两行（第二道保险）
          Promise.resolve().then(function () {
            try { barScan(Math.round(t)); } catch (e) { probe.barScanErr = String(e).slice(0, 140); }
          });
        }
      }
      requestAnimationFrame(tick);
    };
    requestAnimationFrame(tick);

    window.addEventListener("webglcontextlost", function (ev) {
      probe.contextLost.push({ at: Math.round(performance.now()), target: ev && ev.target && ev.target.tagName });
    }, true);
    window.addEventListener("error", function (ev) {
      probe.errors.push({ at: Math.round(performance.now()), message: String(ev && ev.message || ev && ev.error) });
    }, true);
    window.addEventListener("unhandledrejection", function (ev) {
      probe.rejections.push({ at: Math.round(performance.now()), reason: String(ev && ev.reason).slice(0, 300) });
    }, true);

    var watch = function () {
      if (!doc.body || typeof MutationObserver === "undefined") {
        return;
      }
      var now = function () { return Math.round(performance.now()); };
      var mo = new MutationObserver(function (records) {
        for (var i = 0; i < records.length; i++) {
          var r = records[i];
          var j;
          for (j = 0; j < r.addedNodes.length; j++) {
            var a = r.addedNodes[j];
            if (a && a.nodeType === 1) {
              scanNode(a, "mut");
            }
            if (a && a.tagName === "CANVAS") {
              probe.canvasAdded++;
              if (probe.canvasEvents.length < 80) {
                probe.canvasEvents.push({ at: now(), op: "add", cls: a.className || "" });
              }
            } else if (a && a.querySelectorAll) {
              var cs = a.querySelectorAll("canvas");
              if (cs.length) {
                probe.canvasAdded += cs.length;
                if (probe.canvasEvents.length < 80) {
                  probe.canvasEvents.push({ at: now(), op: "add", cls: cs[0].className || "" });
                }
              }
            }
          }
          // #root 整树重建 / 大面积节点移除（含切页、整窗替换）记录一笔。
          if (r.target && (r.addedNodes.length + r.removedNodes.length >= 3 || r.removedNodes.length >= 1) && r.target.id === "root") {
            if (r.addedNodes.length + r.removedNodes.length >= 3) {
              probe.rootRebuilds.push({ at: now(), added: r.addedNodes.length, removed: r.removedNodes.length });
              if (probe.rootRebuilds.length > 20) probe.rootRebuilds.shift();
            }
          } else if (r.removedNodes.length >= 30) {
            probe.rootRebuilds.push({ at: now(), added: r.addedNodes.length, removed: r.removedNodes.length, target: (r.target && r.target.tagName) || "" });
            if (probe.rootRebuilds.length > 20) probe.rootRebuilds.shift();
          }
          for (j = 0; j < r.removedNodes.length; j++) {
            var d = r.removedNodes[j];
            if (d && d.tagName === "CANVAS") {
              probe.canvasRemoved++;
              if (probe.canvasEvents.length < 80) {
                probe.canvasEvents.push({ at: now(), op: "remove", cls: d.className || "" });
              }
            } else if (d && d.querySelectorAll) {
              var ds = d.querySelectorAll("canvas");
              if (ds.length) {
                probe.canvasRemoved += ds.length;
              }
            }
          }
        }
      });
      mo.observe(doc.body, { childList: true, subtree: true });
    };
    if (doc.readyState === "loading") {
      doc.addEventListener("DOMContentLoaded", watch);
    } else {
      watch();
    }

    probe.json = function () {
      return {
        mode: probe.mode,
        bootCount: probe.bootCount,
        bootedAt: probe.bootedAt,
        previousBootAt: probe.previousBootAt,
        sincePreviousBootMs: probe.sincePreviousBootMs,
        longFrameCount: longFrames.length,
        lastLongFrames: longFrames.slice(-20),
        contextLost: probe.contextLost,
        errors: probe.errors.slice(-10),
        rejections: probe.rejections.slice(-10),
        canvasAdded: probe.canvasAdded,
        canvasRemoved: probe.canvasRemoved,
        canvasEvents: probe.canvasEvents.slice(-40),
        contexts: probe.contexts.slice(-60),
        marks: probe.marks,
        contextCount: probe.contexts.length,
        coverEvents: probe.coverEvents.slice(-80),
        coverNow: covers.map(function (c) { return { at: Math.round(c.at), d: c.desc }; }),
        rootRebuilds: probe.rootRebuilds.slice(-20),
        shimmerPatched: probe.shimmerPatched,
        shroudSeen: probe.shroudSeen,
        shroudDone: probe.shroudDone,
        shroudEvents: probe.shroudEvents.slice(-40),
        urlEvents: probe.urlEvents.slice(-30),
        barEvents: probe.barEvents.slice(-40),
        barTimeline: probe.barTimeline.slice(-200),
        barLast: probe.barLast,
        glReadback: GL_CTXS.map(function (g) { return { cls: g.cls, w: g.canvas.width, h: g.canvas.height, scans: g.scans || 0, hits: g.hits || 0, nonZero: g.nonZero || 0, err: g.err || "" }; }),
        glSamples: GL_CTXS.map(function (g) { return { cls: g.cls, w: g.canvas.width, h: g.canvas.height, rows: g.lastRows || [] }; }),
        barScans: probe.barScans,
        barScanErr: probe.barScanErr,
        factEvents: probe.factEvents.slice(-80),
        dockEvents: probe.dockEvents.slice(-60),
        dockAnims: probe.dockAnims.slice(-40),
        dockScans: probe.dockScans,
        dockScanErr: probe.dockScanErr,
        traceLogs: (probe.traceLogs || []).slice(-6),
        unknownShaders: probe.unknownShaders || [],
        visibility: doc.visibilityState,
        hasFocus: doc.hasFocus()
      };
    };
    probe.report = function () {
      return JSON.stringify(probe.json());
    };
  }
  console.info("[renderprobe] mode=" + probe.mode);
})();
