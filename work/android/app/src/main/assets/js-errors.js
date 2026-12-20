(() => {
  'use strict';

  const SESSION_CAP = 50;

  const MAX_TRACE = 2000;

  // 同一错误只在这些次数写本地日志。
  const MARKS = [1, 10, 100, 1000];

  /** 堆栈只留前这么多帧 —— 12 帧足够看出是哪个模块，40 帧只是把预算吃光。 */
  const MAX_FRAMES = 12;

  const seen = Object.create(null);
  let sent = 0;
  let suppressed = 0;

  /**
   * 卫兵：钩子自身的任何异常都必须吞掉。
   *
   * 钩子里再抛异常 → 触发钩子 → 再抛，Chromium 会直接放弃并且原始错误也从
   * console 里消失。宁可少报一条，也不能把用户页面的原始错误弄丢。
   */
  let busy = false;

  function utf8Length(text) {
    try {
      return new TextEncoder().encode(text).length;
    } catch (noEncoder) {
      // 老内核没有 TextEncoder。encodeURIComponent 对非 ASCII 每个字节出 3 个字符
      // （%XX），所以用它算字节数，只是慢一点。
      try {
        return encodeURIComponent(text).replace(/%[0-9A-F]{2}/g, 'x').length;
      } catch (bad) {
        return text.length;
      }
    }
  }

  /** 按字节截断，且不切在字符中间。超了补一个省略号，和 Java 侧 shortenBytes 同口径。 */
  function cutBytes(text, max) {
    const source = String(text == null ? '' : text);
    if (utf8Length(source) <= max) return source;
    let out = '';
    let used = 0;
    for (const ch of source) {
      const size = utf8Length(ch);
      if (used + size > max - 3) break;
      out += ch;
      used += size;
    }
    return out + '…';
  }

  function clipMessage(text) {
    const source = String(text == null ? '' : text).replace(/\s+/g, ' ').trim();
    return source.length <= 200 ? source : source.slice(0, 199) + '…';
  }

  /** 堆栈裁到前 12 帧，再按字节收住。 */
  function trimStack(stack) {
    const source = String(stack == null ? '' : stack);
    if (!source) return '';
    const lines = source.split('\n');
    return cutBytes(lines.slice(0, MAX_FRAMES + 1).join('\n'), MAX_TRACE);
  }

  /**
   * 当前在哪个页面。**每次实时读**，不在加载期缓存 —— 这个文件比 app.js 早得多，
   * 加载期 DOM 还不存在；而且 app.js 会把 dataset.route 改来改去。
   */
  function currentRoute() {
    try {
      const app = document.getElementById('app');
      return (app && app.dataset && app.dataset.route) || '';
    } catch (ignored) {
      return '';
    }
  }

  /** 脚本名只留最后一段，省掉 appassets.androidplatform.net 那半行。 */
  function baseName(url) {
    const source = String(url == null ? '' : url);
    if (!source) return '';
    const cut = source.split('?')[0].split('/').pop();
    return cut || '';
  }

  /**
   * 把任意 reason 归一成 {code, message, stack}。
   *
   * rejection 的 reason 可以是任何东西：Error、字符串、undefined、一个普通对象。
   * 这里绝不假设它有 message，也绝不抛。
   */
  function describe(reason) {
    if (reason && typeof reason === 'object' && typeof reason.message === 'string') {
      return {
        code: (reason.name || 'Error'),
        message: clipMessage(reason.message),
        stack: trimStack(reason.stack)
      };
    }
    if (reason === undefined) {
      return { code: 'undefined', message: '（rejection 的 reason 是 undefined）', stack: '' };
    }
    if (reason === null) {
      return { code: 'null', message: '（rejection 的 reason 是 null）', stack: '' };
    }
    if (typeof reason === 'object') {
      let text;
      try { text = JSON.stringify(reason); } catch (cyclic) { text = Object.prototype.toString.call(reason); }
      return { code: reason.constructor?.name || 'Object', message: clipMessage(text), stack: '' };
    }
    return { code: typeof reason, message: clipMessage(String(reason)), stack: '' };
  }

  function send(stage, code, message, stack, where) {
    if (busy || sent >= SESSION_CAP) return;
    busy = true;
    try {
      const key = [stage, code, message, where].join('|');
      const count = (seen[key] || 0) + 1;
      seen[key] = count;

      if (MARKS.indexOf(count) < 0) {
        suppressed += 1;
        return;
      }
      sent += 1;

      const props = {
        stage: stage,
        code: code,
        msg: message
      };
      if (stack) props.trace = stack;
      if (where) props.where = where;
      const route = currentRoute();
      if (route) props.route = route;
      // seen > 1 才有意义：等于 1 是首犯，写进去只是噪音。
      if (count > 1) props.seen = count;
      if (suppressed > 0) props.suppressed = suppressed;
      console.error('[AIIvideo]', JSON.stringify({ kind: 'js', name: 'js_error', props }));
    } catch (ignored) {
    } finally {
      busy = false;
    }
  }

  // ── 两个入口 ──────────────────────────────────────────────────────────

  /*
   * 用捕获阶段（第三个参数 true）而不是冒泡：脚本解析错误和资源加载错误都不冒泡，
   * 只有捕获阶段能拿到。代价是 <img> 404 这类也会进来，所以下面必须过滤掉。
   */
  window.addEventListener('error', function (event) {
    try {
      // 资源加载失败（<img>/<script>/<link> 的 404）：event.target 是那个元素，
      // 不是 window。这些不是 JS 异常，而且封面那条路 cover.js 已经按自己的口径
      // 报过一遍了（带域名和字节数），这里再报一遍只是把同一个故障说两遍。
      if (event.target && event.target !== window) return;
      // 拿不到 ErrorEvent 的老内核退化成「认 target」的判据，已经过滤过了。
      if (typeof ErrorEvent !== 'undefined' && !(event instanceof ErrorEvent)) return;

      const error = event.error;
      const described = error ? describe(error) : { code: 'Error', message: clipMessage(event.message), stack: '' };
      const where = event.lineno
        ? baseName(event.filename) + ':' + event.lineno + (event.colno ? ':' + event.colno : '')
        : baseName(event.filename);
      send('onerror', described.code, described.message || clipMessage(event.message), described.stack, where);
    } catch (ignored) {
    }
  }, true);

  /*
   * 不调 event.preventDefault()：默认行为（console 里打一行）保持原样。
   * 另记一条带路由和行号的本地日志。
   */
  window.addEventListener('unhandledrejection', function (event) {
    try {
      const described = describe(event.reason);
      send('unhandledrejection', described.code, described.message, described.stack, currentRoute());
    } catch (ignored) {
    }
  });

  /*
   * 给 app.html 那块兜底面板看的标记：钩子活着。
   *
   * 面板要回答的是「白屏是因为哪一层没跑起来」，而这只能是二选一：
   * 连这里都没到 = 这个包本身不完整；到了这里而 app.js 没到 = 旧 WebView
   * 解析不了 app.js。写在这里而不是文件开头，是因为「监听器都挂上了」才
   * 算钩子可用 —— 挂了半截的钩子报不出任何东西。
   */
  window.__hgJsHook = 1;
})();
