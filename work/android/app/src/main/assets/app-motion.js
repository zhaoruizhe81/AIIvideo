// 只持有自己创建的动画，原生预测返回和卡片手势各自接管位移。
(() => {
  'use strict';
  const preference = window.matchMedia?.('(prefers-reduced-motion: reduce)');
  const active = new Map();
  let entering = null;
  let entryVersion = 0;

  function clearEntry() {
    entering?.classList.remove('motion-entering');
    entering = null;
  }

  function stop() {
    entryVersion++;
    active.forEach(animation => animation.cancel());
    active.clear();
    clearEntry();
  }

  function play(node, frames, duration, page = false) {
    if (!node?.animate || preference?.matches) return;
    const app = document.getElementById('app');
    if (app.classList.contains('predictive-active') || app.classList.contains('card-transition-active')) return;
    active.get(node)?.cancel();
    const animation = node.animate(frames, { duration, easing: 'cubic-bezier(.2,.78,.24,1)' });
    active.set(node, animation);
    if (page) {
      entering = app;
      app.classList.add('motion-entering');
    }
    animation.onfinish = animation.oncancel = () => {
      if (active.get(node) !== animation) return;
      active.delete(node);
      if (page) clearEntry();
    };
  }

  function enter() {
    stop();
    // 媒体库和设置只移动页标题，列表与卡片保持在原图层。等同步渲染挂好标题再取节点。
    const app = document.getElementById('app');
    const route = app.dataset.route;
    if (route === 'library' || route === 'settings') {
      const token = entryVersion;
      Promise.resolve().then(() => {
        if (token !== entryVersion || app.dataset.route !== route) return;
        const title = document.querySelector(route === 'library' ? '#content .library-page .my-heading' : '#content .settings-main h1');
        play(title, [{transform:'translateX(' + (route === 'library' ? -8 : 8) + 'px)',opacity:.65},
          {transform:'translateX(0)',opacity:1}], 200);
      });
      return;
    }
    play(document.getElementById('content'), [
      { transform: 'translateY(7px)' },
      { transform: 'translateY(0)' }
    ], 220, true);
  }

  function pulse(button) {
    play(button.querySelector('.nav-icon svg'), [
      { transform: 'translateY(0)' }, { transform: 'translateY(-3px)', offset: .38 },
      { transform: 'translateY(0)' }
    ], 280);
  }

  preference?.addListener?.(stop);
  window.HGMotion = { enter, pulse, stop };
})();
