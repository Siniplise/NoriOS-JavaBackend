/*!
 * nori-alephpro-login.js —— 把官方「接入 AlephPro」页改成"输邮箱直接进"
 *
 * 为什么在运行时改：那个页面是压缩产物（assets/LoginPage-*.js），改源码要重打整个前端；
 * 而且它背后是 better-auth 的 email-OTP，本地 exe 没有发信服务 ⇒ 永远"验证码发送失败"。
 *
 * 做四件事：
 *   1) 去掉「使用 Google 账号接入」和「或」；
 *   2) 「发送验证码」→「接入 AlephPro」；
 *   3) **接管发码请求**：拦下 `/api/auth/email-otp/send-verification-otp`，
 *      直接替它调 `/api/auth/sign-in/email-otp`（后端不看验证码），成功后 reload。
 *      —— 这样验证码那一步根本不会出现，用户视角就是"输邮箱 → 进"。
 *   4) 兜底：capture 阶段拦 form submit（万一 fetch 被别的东西包住）。
 *
 * 上一版只做了 1/2/4，而且把补丁挂在 `#access-gate.show` 上；实测 Google 还在、
 * 验证码流程照走 ⇒ 说明那个 class 判据不可靠。现在不判 class、不判可见性，见着就改。
 *
 * 自述：每次打补丁会 POST /api/auth/client-probe，把"看到了什么"报给后端。
 * 这一层服务端本来完全看不见，上一版就是猜选择器猜错的。
 */
(function () {
  'use strict';

  var PATCHED = 'data-nori-patched';
  var PROBE_URL = '/api/auth/client-probe';
  var SIGNIN_URL = '/api/auth/sign-in/email-otp';
  var SEND_OTP = '/api/auth/email-otp/send-verification-otp';

  // 官方 errors 表里的原文
  var ERR = {
    email_invalid: '请输入有效的邮箱地址',
    network: '网络错误，请重试',
    generic: '接入失败，请稍后重试'
  };

  // 与后端 AccountAuth.validEmail 同规则：四段都非空
  var RE = /^[A-Za-z0-9._%+\-]+@[A-Za-z0-9\-]+(\.[A-Za-z0-9\-]+)*\.[A-Za-z]{2,}$/;

  var probed = false;
  var logging = false;
  /**
   * 「没找到闸门」只报一次。
   *
   * <p>这条是踩出来的：原来每次 patch() 找不到 gate 都上报，而这个脚本在**游戏界面**里
   * 也会一直跑（游戏壳里没有 #access-gate）⇒ 每秒两条 `stage=no-gate` 打到后端，
   * 日志被刷爆、真实信息全被埋掉。
   */
  var noGateReported = false;

  function gate() {
    return document.getElementById('access-gate') || document.querySelector('[id*="access-gate"]');
  }

  function txt(el) {
    return el ? (el.textContent || '').replace(/\s+/g, '') : '';
  }

  function buttons(root) {
    return Array.prototype.slice.call(root.querySelectorAll('button, [role="button"]'));
  }

  function buttonByText(root, re) {
    var list = buttons(root);
    for (var i = 0; i < list.length; i++) {
      if (re.test(txt(list[i]))) return list[i];
    }
    return null;
  }

  /**
   * 这一栏到底要"邮箱"还是"任意字符"？
   *
   * <h2>为什么必须问这个问题</h2>
   * 官方原版是邮箱 + 验证码；但发行包自带的 `nori-runtime-shims.js` 把它改成了
   * `type="text"` + placeholder「输入任意字符即可接入」，语义是**任意非空字符就放行**（访客模式）。
   *
   * <p>如果补丁还按邮箱校验，用户输 `hello` 会被我们报"请输入有效的邮箱地址"，
   * 而页面本身明明接受它 —— 等于**我们把人挡在门外**。反过来，如果一律不校验，
   * 又失去了"输邮箱换真实账号（带存档）"的能力。
   *
   * <p>所以：形态是 email（没被改）⇒ 按邮箱办；被改成 text / 提示"任意字符" ⇒ 只在
   * 值长得像邮箱时才按邮箱办，否则**放行给页面自己**。
   */
  function needsEmail(root) {
    // 2026-12-25 起「直接接入」不再是免登录 guest：和「接入 AlephPro」一样
    // 输邮箱、真实 sign-in、带 cookie 进世界。发行包 shim 的访客标记
    // （nori.local.access.v1）会在 boot 时清掉，不再区分“任意字符”形态。
    return true;
  }

  /**
   * 找邮箱输入框。
   *
   * <h2>★ 为什么不能只按 type="email" 找</h2>
   * 发行包自带的 `nori-runtime-shims.js` 会把这一栏改成
   * `type="text"` + `autocomplete="off"`（它把这个框当"装饰性接入框"用）。
   * 于是 `input.field[type=email]` / `input[type=email]` / `input[autocomplete=email]`
   * **三个选择器全部落空** ⇒ 补丁里的方向纠正、光标保护、novalidate 一次都没跑过，
   * 而日志上看起来"补丁已生效"（因为按钮改名那部分走的是别的选择器）。
   *
   * <p>所以按类名兜底，并且用与它自己完全一致的 `form input.field`。
   */
  function emailInput(root) {
    return root.querySelector('input.field[type="email"]')
      || root.querySelector('input[type="email"]')
      || root.querySelector('input[autocomplete="email"]')
      || root.querySelector('form input.field')
      || root.querySelector('input[data-nori-access-bypass]');
  }

  function submitButton(root) {
    return root.querySelector('button[type="submit"]') || buttonByText(root, /发送验证码|接入/);
  }

  /**
   * 待显示的错误文案。
   *
   * <p>为什么要记住它：官方这一块是 React 管理的，我们在里面插的节点
   * 会在下一次 re-render 时被**冲掉**（实测：点了按钮红字闪一下就没了）。
   * 所以把文案存下来，`patch()` 每轮检查一次，掉了就补回去。
   */
  var pendingError = null;

  /** 在按钮下方插一行红字（官方错误就长这样）。 */
  function showError(anchor, text) {
    if (!anchor) return;
    pendingError = text;
    var box = anchor.parentNode;
    if (!box) return;
    var prev = box.querySelector('.nori-aleph-error');
    if (prev) prev.remove();
    var el = document.createElement('div');
    el.className = 'nori-aleph-error';
    el.textContent = text;
    el.style.cssText = 'margin-top:10px;text-align:center;font-size:12px;line-height:1.6;'
      + 'letter-spacing:.04em;color:#e5484d';
    anchor.insertAdjacentElement('afterend', el);
  }

  function clearError() {
    pendingError = null;
    var el = document.querySelector('.nori-aleph-error');
    if (el) el.remove();
  }

  /** 错误被 React 冲掉时补回来。 */
  function restoreError(root) {
    if (!pendingError || document.querySelector('.nori-aleph-error')) return;
    var anchor = submitButton(root);
    if (anchor) showError(anchor, pendingError);   // showError 会重置 pendingError，值一样
  }

  /** 去掉 Google 那一栏与「或」。按文案/正则找，不按 class（class 是压缩过的）。 */
  function hideGoogle(root) {
    var google = buttonByText(root, /Google/i);
    if (!google) {
      // 有些实现不是 button，而是一整块可点区域
      var all = root.querySelectorAll('*');
      for (var i = 0; i < all.length; i++) {
        if (all[i].children.length === 0 && /Google/i.test(all[i].textContent || '')) {
          google = all[i];
          break;
        }
      }
    }
    if (google) {
      var box = google;
      var up = google.parentElement;
      // 连着只有它一个孩子的外层一起藏，否则中间会留一条空行
      while (up && up !== root && up.children.length === 1) {
        box = up;
        up = up.parentElement;
      }
      if (box.style.display !== 'none') box.style.display = 'none';
    }
    var split = root.querySelector('.split');
    if (split && split.style.display !== 'none') split.style.display = 'none';
    return !!google;
  }

  /** 「发送验证码」→「接入 AlephPro」。 */
  function relabel(root) {
    var send = submitButton(root);
    if (send && txt(send).indexOf('接入') < 0 && txt(send).indexOf('正在') < 0) {
      send.textContent = '接入 AlephPro';
    }
    var busy = buttonByText(root, /正在发送/);
    if (busy) busy.textContent = '正在接入…';
    return send ? txt(send) : '';
  }

  /**
   * 光标保护：阻止"打的字插到最前面"。
   *
   * <h2>现象</h2>
   * 在这个框里逐字输入 `abcdefg`，会变成 `gfedcba` 的顺序（看起来"字是反的"）。
   * 实测：先输入 `abcdefg 测试`，再输一个 `X`，结果是 **`Xabcdefg 测试`** ——
   * 不是字符方向错了，是**插入点一直被复位到 0**，每个新字符都插到开头。
   *
   * <h2>原因</h2>
   * 发行包自带的 `nori-runtime-shims.js` 把邮箱框从 `type=email` 改成 `type=text`，
   * 并在 `document` 上挂了一个 `attributeFilter:["type","placeholder","disabled"]` 的
   * MutationObserver 反复重写这些属性。而 React 那边是受控组件，每次 onChange 之后
   * 也会动 `disabled` ⇒ observer 触发 ⇒ 属性被重写 ⇒ 浏览器把插入点复位。
   * 那是别人的脚本（只读工作区），只能在**我们这一侧**兜住。
   *
   * <h2>做法</h2>
   * 在 input 事件之后放到下一个宏任务里检查（那时 React 已经跑完，才能看出它有没有复位）：
   * 有焦点 + 有内容 + 插入点为 0 ⇒ 放回末尾。
   * 不做无条件的 `setSelectionRange(len, len)`：用户按 Home / 点中间想编辑时不该被抢回去
   * （那种情况不产生 input 事件，这条判据天然把它们排除掉）。
   */
  function guardCaret(input) {
    if (!input || input.__noriCaretGuarded) return;
    input.__noriCaretGuarded = true;

    // ① 打字：**自己往末尾追加**，不让浏览器按（已被复位的）插入点插字符。
    //    为什么必须接管：光标每次都被复位到 0，靠事后 setSelectionRange 追不上 ——
    //    两次按键之间的复位时机不受我们控制，实测仍然会插到最前面。
    //    只拦 insertText（纯文本插入）；IME 组字（insertCompositionText）、删除、粘贴一律放行，
    //    否则中文输入法会被打断。
    input.addEventListener('beforeinput', function (e) {
      if (e.inputType !== 'insertText' || e.data == null || e.isComposing) return;
      e.preventDefault();
      var next = (input.value || '') + e.data;
      try {
        var setter = Object.getOwnPropertyDescriptor(
          window.HTMLInputElement.prototype, 'value').set;
        setter.call(input, next);
        input.dispatchEvent(new Event('input', { bubbles: true }));
        input.setSelectionRange(next.length, next.length);
      } catch (err) {
        // 设不了就交回浏览器（退化成原来的行为，不会更差）
      }
    }, true);

    // ② 兜底：任何原因把插入点复位到 0，都放回末尾
    input.addEventListener('input', function () {
      setTimeout(function () {
        if (document.activeElement !== input) return;
        var len = (input.value || '').length;
        if (len > 0 && input.selectionStart === 0) {
          try {
            input.setSelectionRange(len, len);
          } catch (e) { /* 某些 type 不允许设选区，忽略 */ }
        }
      }, 0);
    }, true);
  }

  /**
   * 邮箱输入框的"方向/字距"体检与纠正。
   *
   * <h2>为什么需要</h2>
   * 官方样式表里有一条给验证码格子用的
   * `[data-input-otp] { letter-spacing: -.6em !important }` —— 负字距把每个字符往左挤，
   * 挤到重叠时看起来就是"字是反的"。另外别处用 `direction:rtl` 做左右交错布局（`.stub:nth-child(2n)`），
   * 一旦被继承到输入框，打字就会从右往左。
   *
   * <h2>为什么只改"异常"的、不无脑覆盖</h2>
   * 官方样式本身是正常的（我们只该在它出错时兜一下）。无脑 `direction:ltr` 会盖掉将来
   * 真正的多语言适配，属于"修了一个 bug、埋了一个更大的"。
   *
   * @returns 被纠正项的简短描述（正常时为空串），用于自述
   */
  function fixInputDirection(root) {
    var input = emailInput(root);
    if (!input) return '';
    var cs = window.getComputedStyle(input);
    var bad = [];
    if (cs.direction === 'rtl') {
      input.style.direction = 'ltr';
      bad.push('rtl');
    }
    if (parseFloat(cs.letterSpacing) < 0) {
      input.style.letterSpacing = 'normal';
      bad.push('neg-ls');
    }
    if (cs.textAlign === 'right') {
      input.style.textAlign = 'left';
      bad.push('align-right');
    }
    if ((cs.unicodeBidi || '').indexOf('bidi-override') >= 0) {
      input.style.unicodeBidi = 'normal';
      bad.push('bidi');
    }
    return bad.join(',');
  }

  /** 输入框当前的计算样式（自述用：服务端看不见 DOM，只能靠这个判断"字为什么是反的"）。 */
  function inputStyleOf(root) {
    var input = emailInput(root);
    if (!input) return null;
    var cs = window.getComputedStyle(input);
    return {
      dir: cs.direction,
      ls: cs.letterSpacing,
      align: cs.textAlign,
      bidi: cs.unicodeBidi,
      type: input.type,
      otp: input.hasAttribute('data-input-otp')
    };
  }

  /** 自述一次（每次页面加载只报一次，避免刷日志）。 */
  function probe(root, stage, note) {
    // ★ 只有 patched 才占用 probed。
    //   原来 `stage !== 'patched'` 也会占用 —— 于是页面刚打开时（还没有闸门）
    //   报一次 no-gate 就把名额用掉了，等闸门真的出现、补丁真的打上了，
    //   自述再也不发 ⇒ 服务端永远不知道补丁到底有没有生效。
    if (probed) return;
    if (stage === 'patched') probed = true;
    var payload = {
      stage: stage,
      gateFound: !!root,
      gateVisible: !!(root && (root.offsetParent !== null || root.getBoundingClientRect().height > 0)),
      buttons: root ? buttons(root).map(txt).slice(0, 12) : [],
      googleHidden: root ? !buttonByText(root, /Google/i) : false,
      patched: !!(root && root.hasAttribute(PATCHED)),
      buttonText: root ? txt(submitButton(root)) : '',
      inputStyle: root ? inputStyleOf(root) : null,
      url: location.href,
      note: note || ''
    };
    try {
      fetch(PROBE_URL, {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        credentials: 'same-origin',
        body: JSON.stringify(payload),
        keepalive: true
      }).catch(function () {});
    } catch (e) { /* 自述失败无所谓 */ }
  }

  /** 真正登录。成功后 reload —— 前端靠 get-session 判断登录态，我们不用碰它。 */
  function doLogin(email) {
    return fetch(SIGNIN_URL, {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ email: email })
    }).then(function (r) {
      if (r.status === 400) throw new Error('invalid_email');
      if (!r.ok) throw new Error('http_' + r.status);
      return r.json();
    }).then(function (data) {
      if (!data || !data.token) throw new Error('no_token');
      return true;
    });
  }

  /**
   * 接管"发码"请求 —— 这是"直接登入"的关键一步。
   *
   * 页面点「接入 AlephPro」时调的是 `sendEmailOtp(email)`，内部就是
   * `POST /api/auth/email-otp/send-verification-otp`。我们在这里把它换掉：
   * 不发码、直接登录、reload。验证码那一步因此不会出现。
   */
  function hookFetch() {
    if (window.__noriAlephFetchHooked) return;
    window.__noriAlephFetchHooked = true;
    var orig = window.fetch;
    window.fetch = function (input, init) {
      var url = typeof input === 'string' ? input : (input && input.url) || '';
      if (url.indexOf(SEND_OTP) >= 0) {
        var body = {};
        try { body = JSON.parse((init && init.body) || '{}'); } catch (e) { body = {}; }
        var email = (body.email || '').trim();
        var root = gate();
        var anchor = root ? submitButton(root) : null;
        clearError();
        if (!RE.test(email)) {
          showError(anchor, ERR.email_invalid);
          return Promise.resolve(new Response('{"success":false}', {
            status: 400, headers: { 'content-type': 'application/json' }
          }));
        }
        return doLogin(email).then(function () {
          // 先把响应交回去（让调用方的 await 正常结束），再离开页面
          setTimeout(function () { location.reload(); }, 0);
          return new Response('{"success":true}', {
            status: 200, headers: { 'content-type': 'application/json' }
          });
        }).catch(function (e) {
          showError(anchor, e && e.message === 'invalid_email' ? ERR.email_invalid : ERR.generic);
          return new Response('{"success":false}', {
            status: 500, headers: { 'content-type': 'application/json' }
          });
        });
      }
      return orig.apply(this, arguments);
    };
  }

  /** 兜底：fetch 被别的东西包住时，仍然从 DOM 层拦一次 submit。 */
  function onSubmitCapture(e) {
    var root = gate();
    if (!root || !e.target || e.target.tagName !== 'FORM') return;
    var input = emailInput(root);
    if (!input) return;            // 验证码那一步（如果出现）放行
    var email = (input.value || '').trim();
    if (!email) return;                       // 空值交给页面自己处理
    e.preventDefault();
    e.stopPropagation();
    e.stopImmediatePropagation();
    clearError();
    if (!RE.test(email)) {
      showError(submitButton(root), ERR.email_invalid);
      return;
    }
    doLogin(email).then(function () {
      location.reload();
    }).catch(function (err) {
      showError(submitButton(root),
        err && err.message === 'invalid_email' ? ERR.email_invalid : ERR.generic);
    });
  }

  function patch() {
    var root = gate();
    if (!root) {
      if (!noGateReported) {
        noGateReported = true;
        probe(null, 'no-gate', '页面上找不到 #access-gate（此后再不重复上报）');
      }
      return;
    }
    // 不判 class、不判可见性：隐藏状态下改了也无害，可见时立刻就对了
    var hid = hideGoogle(root);
    var btn = relabel(root);
    // ★ 关掉浏览器的原生校验：那个 input 是 `type=email required`，
    //   邮箱写错时浏览器会**直接拦掉 submit**（弹一个原生气泡），
    //   结果是"我们的拦截"和"官方的红字"都没机会跑。加 novalidate 后由我们自己判。
    guardCaret(emailInput(root));
    var fixed = fixInputDirection(root);
    var emailForm = emailInput(root) ? emailInput(root).form : null;
    if (emailForm && !emailForm.noValidate) emailForm.noValidate = true;
    if (!root.hasAttribute(PATCHED)) {
      root.setAttribute(PATCHED, '1');
      root.addEventListener('submit', onSubmitCapture, true);
    }
    // 第三层兜底：万一发码请求没被拦住、页面已经走到"输验证码"那一步，
    // 就把验证码自动填好并提交（后端不看验证码），用户仍然只需要输邮箱。
    autoCode(root);
    // 红字被 React 冲掉就补回来
    restoreError(root);
    if (!probed) probe(root, 'patched',
      'googleHidden=' + hid + ' button=' + btn + (fixed ? ' fixed=' + fixed : ''));
  }

  /**
   * 走到验证码那一步时自动填码 + 提交。
   *
   * <p>官方用的是 `input-otp` 那套（`data-input-otp` 属性 + 受控 value），
   * 直接改 `.value` 不一定被 React 接受，所以用 `nativeSetter + input 事件` 那套写法；
   * 改不动也不报错——用户照旧手填，功能不退化。
   */
  function autoCode(root) {
    if (emailInput(root)) return;                 // 还在邮箱那一步，不用管
    var otp = root.querySelector('input[data-input-otp], input[autocomplete="one-time-code"]');
    if (!otp || otp.__noriFilled) return;

    var code = '000000';
    try {
      var setter = Object.getOwnPropertyDescriptor(
        window.HTMLInputElement.prototype, 'value').set;
      setter.call(otp, code);
      otp.dispatchEvent(new Event('input', { bubbles: true }));
      otp.dispatchEvent(new Event('change', { bubbles: true }));
      otp.__noriFilled = true;
    } catch (e) {
      return;
    }
    // 等 React 把状态吃掉再点提交，否则按钮拿到的是空值
    setTimeout(function () {
      var go = buttonByText(root, /验证并接入|接入/);
      if (go && !go.disabled) go.click();
    }, 120);
  }

  function boot() {
    if (logging) return;
    logging = true;
    // 发行包 shim 在 document 捕获阶段拦 submit（stopImmediatePropagation）走假访客；
    // 必须挂到 window 捕获阶段更早一步，否则永远轮不到这里。
    if (!window.__noriAlephSubmitHooked) {
      window.__noriAlephSubmitHooked = true;
      window.addEventListener('submit', onSubmitCapture, true);
    }
    // 清掉旧版“直接接入”留下的访客标记：不清的话发行包 shim 会继续伪造
    // get-session，真实登录后的 cookie 反而不被看见。
    try { sessionStorage.removeItem('nori.local.access.v1'); } catch (e) { /* 隐私模式等 */ }
    hookFetch();
    patch();
    // 入场动画期间节点会反复重建 ⇒ 跟着改。
    // ★ 必须节流：observer 挂在 documentElement 上，进游戏后界面每秒变几十次，
    //   不节流等于每帧扫一遍按钮与输入框（纯浪费，且会把主线程拖慢）。
    var lastPatch = 0;
    function patchThrottled() {
      var now = Date.now();
      if (now - lastPatch < 500) return;
      lastPatch = now;
      patch();
    }
    try {
      new MutationObserver(patchThrottled)
        .observe(document.documentElement, { childList: true, subtree: true, characterData: true });
    } catch (e) { /* 老浏览器没有 observer 也能靠下面的定时器 */ }
    setInterval(patchThrottled, 600);
    // 页面可能很晚才渲染出闸门：再补两次自述，免得"没看见"就永远不知道
    setTimeout(function () { if (!probed) probe(gate(), 'late', '1.5s 时仍未见闸门'); }, 1500);
    setTimeout(function () { if (!probed) probe(gate(), 'late', '5s 时仍未见闸门'); }, 5000);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
