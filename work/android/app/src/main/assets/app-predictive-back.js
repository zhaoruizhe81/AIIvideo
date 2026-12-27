// 普通脚本先于 app.js 加载。这里只注册入口，手势开始后才读取页面和路由状态。
(() => {
  'use strict';
  let current = null;

  function cancelFrame(gesture) {
    if (gesture.frame != null) cancelAnimationFrame(gesture.frame);
    gesture.frame = null;
  }

  function clear(gesture) {
    if (!gesture || current !== gesture) return;
    current = null;
    if (gesture.card) {
      if (gesture.card.phase === 'dragging') gesture.card.cancel();
      return;
    }
    cancelFrame(gesture);
    if (gesture.timer != null) clearTimeout(gesture.timer);
    gesture.observer?.disconnect();
    // 返回可能已把原节点移回 #content。只拆还挂在本次预览里的父子关系。
    if (gesture.preview.contains(gesture.source)) gesture.source.remove();
    gesture.preview.remove();
    document.getElementById('app').classList.remove('predictive-active');
    scroll.style.removeProperty('transition');
    scroll.style.removeProperty('transform');
  }

  window.clearPredictivePreview = () => clear(current);

  function previewHeader(destination) {
    const header = document.querySelector('#app > .app-top').cloneNode(true);
    header.querySelector('.header-settings').hidden = destination !== 'library';
    if (destination === 'library') {
      const input = header.querySelector('.search-input');
      input.placeholder = '搜索历史、喜欢和收藏';
      input.value = state.libraryQuery;
    }
    header.querySelectorAll('[id]').forEach(node => node.removeAttribute('id'));
    return header;
  }

  window.hgPredictiveBackStart = fromRight => {
    clear(current);
    window.HGMotion?.stop();
    if (reducedMotionQuery?.matches || document.getElementById('source-wait').open ||
        !document.getElementById('setup-overlay').hidden || !confirmOverlay.hidden || !unlockOverlay.hidden ||
        window.HGDownloads?.visible() || window.localDataPageOpen?.() || window.libraryManaging?.() || !searchHistoryPanel.hidden) return false;
    if (state.route === 'detail' && detailCard) {
      if (!detailCard.begin()) return false;
      current = { card: detailCard, fromRight };
      return true;
    }
    const destination = backDestination();
    const fromDetail = state.route === 'detail' && state.previous?.route === destination && state.previous.pageNode;
    const snapshot = fromDetail ? state.previous : screenSnapshots[destination];
    if (!snapshot?.pageNode || snapshot.pageNode.isConnected || (!fromDetail && snapshot.source !== window.HG_SOURCE_KEY)) return false;

    const app = document.getElementById('app');
    const preview = document.createElement('div');
    preview.className = 'back-preview';
    preview.setAttribute('aria-hidden', 'true');
    if (state.route === 'detail' || state.route === 'settings') preview.appendChild(previewHeader(destination));
    const holder = document.createElement('div');
    holder.style.transform = `translateY(${-snapshot.scrollTop}px)`;
    holder.appendChild(snapshot.pageNode);
    preview.appendChild(holder);
    app.appendChild(preview);
    preview.querySelectorAll('.film-row,.filter-row,.home-tag-scroll').forEach((row, index) => {
      row.scrollLeft = snapshot.horizontalScroll?.[index] || 0;
    });
    app.classList.add('predictive-active');
    scroll.style.transition = 'none';
    current = { preview, source: snapshot.pageNode, direction: fromRight ? -1 : 1 };
    return true;
  };

  window.hgPredictiveBackProgress = progress => {
    const gesture = current;
    // 回弹、提交动画和等候换页都持有计时器，期间不再接收拖动进度。
    if (!gesture || gesture.timer != null) return;
    progress = Math.max(0, Math.min(1, progress));
    if (gesture.card) {
      if (state.route === 'detail' && gesture.card === detailCard && gesture.card.phase === 'dragging') {
        gesture.card.predictive(progress, gesture.fromRight);
      }
      return;
    }
    gesture.progress = progress;
    if (gesture.frame != null) return;
    gesture.frame = requestAnimationFrame(() => {
      if (current !== gesture || gesture.timer != null) return;
      gesture.frame = null;
      scroll.style.transform = `translate3d(${gesture.direction * gesture.progress * 100}%,0,0)`;
    });
  };

  window.hgPredictiveBackCancel = () => {
    const gesture = current;
    if (!gesture || gesture.timer != null) return;
    if (gesture.card) return clear(gesture);
    cancelFrame(gesture);
    scroll.style.transition = 'transform 180ms ease-out';
    scroll.style.transform = 'translate3d(0,0,0)';
    gesture.timer = setTimeout(() => clear(gesture), 180);
  };

  function commit(gesture) {
    if (current !== gesture) return;
    const oldPage = content.firstElementChild;
    try {
      const handled = window.hgBack();
      // hgBack 可能同步换页，也可能在返回前启动下一次手势。
      if (current !== gesture) return;
      if (!handled || content.firstElementChild !== oldPage) return clear(gesture);
      gesture.observer = new MutationObserver(() => {
        if (current === gesture && content.firstElementChild !== oldPage) clear(gesture);
      });
      gesture.observer.observe(content, { childList: true });
      gesture.timer = setTimeout(() => clear(gesture), 1500);
    } catch (error) {
      clear(gesture);
      throw error;
    }
  }

  window.hgPredictiveBackCommit = () => {
    const gesture = current;
    if (!gesture) return window.hgBack();
    if (gesture.timer != null) return true;
    if (gesture.card) {
      if (state.route === 'detail' && gesture.card === detailCard && gesture.card.phase === 'dragging' &&
          confirmOverlay.hidden && unlockOverlay.hidden) {
        current = null;
        gesture.card.close();
        return true;
      }
      clear(gesture);
      return window.hgBack();
    }
    cancelFrame(gesture);
    scroll.style.transition = 'transform 150ms ease-out';
    scroll.style.transform = `translate3d(${gesture.direction * 100}%,0,0)`;
    gesture.timer = setTimeout(() => commit(gesture), 150);
    return true;
  };
})();
