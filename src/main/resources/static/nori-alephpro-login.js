/*!
 * nori-alephpro-login.js —— 把官方「接入 AlephPro」页改成"输邮箱直接进"
 *
 * 为什么要在运行时改，而不是改前端源码：
 *   · 那个页面是压缩后的产物（assets/LoginPage-*.js），改源码等于把整个前端重打一遍；
 *   · 它背后的接口是 better-auth 的 email-OTP（发验证码 → 输码 → 登录），
 *     本地 exe 没有发信服务，所以永远卡在「验证码发送失败，请稍后再试」。
 *
 * 我们做的三件事（只碰 UI，不碰 React 状态机）：
 *   1) 去掉「使用 Google 账号接入」那一栏和「或」分隔；
 *   2) 把「发送验证码」改成「接入 AlephPro」；
 *   3) 提交时拦下来，直接调 /api/auth/sign-in/email-otp（后端不校验验证码），
 *      成功后 reload —— 前端靠 /api/auth/get-session 判断登录态，所以我们不用碰它。
 *
 * 错误提示沿用官方的样子：按钮下方一行红字，文案用官方那套（AccountAuth 同源规则）。
 *
 * 注入方式：反代在 GET / 的 HTML 里插一行 <script src="/nori-alephpro-login.js">。
 * 不改 NoriOSNew 里的任何文件（那是只读工作区）。
 */
(function () {
  'use strict';

  var GATE = '#access-gate';
  var PATCHED = 'data-nori-patched';

  // 官网文案（取自 LoginPage chunk 里的 errors 表）
  var ERR = {
    email_invalid: '请输入有效的邮箱地址',
    network: '网络错误，请重试',
    generic: '接入失败，请稍后重试'
  };

  // 与后端 AccountAuth.validEmail 同一条规则：四段都非空
  var RE = /^[A-Za-z0-9._%+\-]+@[A-Za-z0-9\-]+(\.[A-Za-z0-9\-]+)*\.[A-Za-z]{2,}$/;

  function gate() {
    return document.querySelector(GATE);
  }

  /** 页面上某个按钮（按可见文字找，比按 class 稳：压缩后 class 可能变，文案不会）。 */
  function buttonByText(root, text) {
    var list = root.querySelectorAll('button, [role="button"]');
    for (var i = 0; i < list.length; i++) {
      var t = (list[i].textContent || '').replace(/\s+/g, '');
      if (t === text) return list[i];
    }
    return null;
  }

  /** 邮箱那一步的提交按钮。官方结构是 `input.field[type=email]` 后面紧跟 `button[type=submit]`。 */
  function submitButton(root) {
    return root.querySelector('button[type="submit"]') || buttonByText(root, '发送验证码');
  }

  function emailInput(root) {
    return root.querySelector('input.field[type="email"]')
      || root.querySelector('input[type="email"]');
  }

  /** 在按钮下方插一行红字（官方的错误就长这样）。重复调用会替换上一条。 */
  function showError(anchor, text) {
    if (!anchor) return;
    var prev = anchor.parentNode && anchor.parentNode.querySelector('.nori-aleph-error');
    if (prev) prev.remove();
    var el = document.createElement('div');
    el.className = 'nori-aleph-error';
    el.textContent = text;
    el.style.cssText = [
      'margin-top:10px', 'text-align:center', 'font-size:12px', 'line-height:1.6',
      'letter-spacing:.04em', 'color:#e5484d'
    ].join(';');
    anchor.insertAdjacentElement('afterend', el);
  }

  function clearError() {
    var el = document.querySelector('.nori-aleph-error');
    if (el) el.remove();
  }

  /** 去掉 Google 那一栏与「或」。React 重渲染会把它们加回来，所以每次都做一遍（幂等）。 */
  function hideGoogle(root) {
    var google = buttonByText(root, '使用Google账号接入') || buttonByText(root, '使用 Google 账号接入');
    if (google) {
      // 只藏按钮会在中间留一条空行；连带它外面那层只有它一个孩子的包装一起藏
      var box = google;
      var wrap = google.parentElement;
      while (wrap && wrap !== root && wrap.children.length === 1) {
        box = wrap;
        wrap = wrap.parentElement;
      }
      box.style.display = 'none';
    }
    // 「或」那一条：官方结构是 `<div class="split"><i/><span>或</span><i/></div>`
    var split = root.querySelector('.split');
    if (split) split.style.display = 'none';
  }

  /** 把「发送验证码」改成「接入 AlephPro」。 */
  function relabel(root) {
    var send = submitButton(root);
    if (send && send.textContent.indexOf('接入') < 0) {
      send.textContent = '接入 AlephPro';
      send.setAttribute(PATCHED, '1');
    }
    var sending = buttonByText(root, '正在发送…');
    if (sending) sending.textContent = '正在接入…';
  }

  /**
   * 真正登录：不经过"发码"，直接调 sign-in/email-otp。
   *
   * 成功后 reload —— 这是最省事也最稳的一步：
   * 前端启动时用 /api/auth/get-session 决定进不进得去，我们只要让那个接口认得这个 cookie。
   */
  function doLogin(email, anchor) {
    clearError();
    if (!RE.test(email)) {
      showError(anchor, ERR.email_invalid);
      return;
    }
    fetch('/api/auth/sign-in/email-otp', {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ email: email })
    }).then(function (r) {
      if (r.status === 400) {
        return r.text().then(function () {
          showError(anchor, ERR.email_invalid);
          throw new Error('handled');
        });
      }
      if (!r.ok) {
        throw new Error('HTTP ' + r.status);
      }
      return r.json();
    }).then(function (data) {
      if (!data || !data.token) {
        throw new Error('no token');
      }
      location.reload();
    }).catch(function (e) {
      if (e && e.message === 'handled') return;
      showError(anchor, e && e.message && e.message.indexOf('HTTP') === 0 ? ERR.network : ERR.generic);
    });
  }

  /** 拦住提交（capture 阶段 + stopPropagation，React 的 onSubmit 收不到）。 */
  function onSubmitCapture(e) {
    var root = gate();
    if (!root || !e.target || e.target.tagName !== 'FORM') return;
    // 只拦"邮箱那一步"的表单；验证码那一步（万一出现）放行
    var input = emailInput(root);
    if (!input) return;
    e.preventDefault();
    e.stopPropagation();
    doLogin((input.value || '').trim(), submitButton(root));
  }

  var lastState = '';

  function patch() {
    var root = gate();
    if (!root) return;
    var active = root.className.indexOf('show') >= 0;
    if (!active) return;

    hideGoogle(root);
    relabel(root);

    var state = 'active';
    if (state !== lastState) {
      lastState = state;
      // 只挂一次：挂在容器上，容器不会因为 React 重渲染而被换掉
      if (!root.hasAttribute(PATCHED)) {
        root.setAttribute(PATCHED, '1');
        root.addEventListener('submit', onSubmitCapture, true);
      }
    }
  }

  function boot() {
    patch();
    // 页面是 React 渲染 + 有入场动画，节点会反复重建：用 observer 跟着改
    var mo = new MutationObserver(function () {
      patch();
    });
    mo.observe(document.body, { childList: true, subtree: true });
    // 兜底：有些改动不触发 childList（只改 textContent）
    setInterval(patch, 800);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
