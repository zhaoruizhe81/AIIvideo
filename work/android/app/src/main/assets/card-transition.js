/* App Store style card controller for the WebView. Layout/gesture adaptation is
 * local; settling uses the MIT-licensed flip-toolkit spring (bundled offline).
 * One geometry model drives opening, interactive dismissal, cancellation and return.
 */
(() => {
  const motionPreference = window.matchMedia?.('(prefers-reduced-motion: reduce)');
  const mix = (a, b, p) => a + (b - a) * p;
  const clamp = value => Math.max(0, Math.min(1, value));
  const rect = value => ({ x: value.left, y: value.top, w: value.width, h: value.height });
  const local = (value, origin) => ({ x: value.left - origin.left, y: value.top - origin.top, w: value.width, h: value.height });
  // 不用 Object.fromEntries：那是 Chrome 73，而这条链要照顾到 Chrome 58。
  // 每次转场都要算几十次，所以写成显式 reduce，不去凑数组再转对象。
  const interpolate = (a, b, p) => Object.keys(a).reduce((out, key) => {
    out[key] = mix(a[key], b[key], p);
    return out;
  }, {});
  const position = value => value.split(' ').map(part => parseFloat(part) / 100);
  const stripIds = node => { node.removeAttribute('id'); node.querySelectorAll('[id]').forEach(child => child.removeAttribute('id')); };

  class CardTransition {
    static capture(trigger) {
      if (motionPreference?.matches || !window.FlipToolkit?.spring) return null;
      const element = trigger?.closest('.film-card,.history-card,.hero,.category-spotlight');
      if (!element) return null;
      window.HGMotion?.stop();
      const art = element.querySelector('.poster,.history-poster') || element;
      const image = art.querySelector('.hero-slide:last-child img,img[data-cover]');
      const title = element.querySelector('.film-title,.history-copy strong,.hero-copy h2,.category-spotlight-copy h2,h2');
      const bounds = element.getBoundingClientRect();
      if (!bounds.width || !bounds.height) return null;
      const textStyle = getComputedStyle(title || element);
      const header = document.querySelector('#app > .app-top').cloneNode(true);
      stripIds(header);
      return {
        element, bounds: rect(bounds), art: rect(art === element ? bounds : art.getBoundingClientRect()),
        title: title ? rect(title.getBoundingClientRect()) : null,
        titleSize: title ? parseFloat(textStyle.fontSize) : 12,
        titleText: title?.textContent || '',
        titleColor: textStyle.color,
        radius: parseFloat(getComputedStyle(art).borderRadius) || 10,
        image: image?.naturalWidth ? image.currentSrc || image.src : '',
        imageWidth: image?.naturalWidth || 1, imageHeight: image?.naturalHeight || 1,
        imagePosition: position(image ? getComputedStyle(image).objectPosition : '50% 50%'), header,
        compact: document.getElementById('compact-category').cloneNode(true),
        extras: [...element.querySelectorAll('.poster-score,.film-info,.history-status,.history-hint,.progress,.hero-label,.hero-action,.hero-index,.category-spotlight-copy button')].map(node => {
          const style = getComputedStyle(node);
          return { node: node.cloneNode(true), rect: rect(node.getBoundingClientRect()),
            font: style.font, color: style.color, background: style.backgroundColor, radius: style.borderRadius };
        })
      };
    }

    constructor(options) {
      Object.assign(this, options);
      this.phase = 'ready';
      this.revision = 0;
      this.onMotionChange = () => {
        if (!motionPreference.matches || !this.surface) return;
        this.touch = null;
        const closing = this.phase === 'closing';
        this.settle(closing ? this.small : this.full, closing);
      };
      motionPreference?.addListener?.(this.onMotionChange);
      this.onTouchStart = event => this.touchStart(event);
      this.onTouchMove = event => this.touchMove(event);
      this.onTouchEnd = event => this.touchEnd(event);
      this.onTouchCancel = () => { if (this.touch?.dragging) this.cancel(); this.touch = null; };
      this.onClick = event => {
        if (performance.now() < (this.suppressClickUntil || 0) ||
            (this.phase !== 'opened' && !event.target.closest('[data-back]'))) {
          event.preventDefault(); event.stopImmediatePropagation();
        }
      };
      this.app.addEventListener('touchstart', this.onTouchStart, { passive: true, capture: true });
      this.app.addEventListener('touchmove', this.onTouchMove, { passive: false, capture: true });
      this.app.addEventListener('touchend', this.onTouchEnd, { passive: true, capture: true });
      this.app.addEventListener('touchcancel', this.onTouchCancel, { passive: true, capture: true });
      this.app.addEventListener('click', this.onClick, true);
    }

    measure() {
      const origin = this.app.getBoundingClientRect();
      const scrollTop = this.scroll.scrollTop;
      this.width = origin.width; this.height = origin.height;
      this.full = { x: 0, y: 0, w: this.width, h: this.height, radius: 0, shape: 1, contentScale: 1 };
      this.small = { x: this.source.bounds.x - origin.left, y: this.source.bounds.y - origin.top,
        w: this.source.bounds.w, h: this.source.bounds.h, radius: this.source.radius, shape: 0, contentScale: 1 };
      const art = this.content.querySelector('.detail-art');
      const title = this.content.querySelector('.detail-copy h1');
      this.hasTargetArt = Boolean(art); this.hasTargetTitle = Boolean(title);
      this.targetArt = art ? local(art.getBoundingClientRect(), origin) : { x: 0, y: -scrollTop, w: this.width, h: 385 };
      this.targetTitle = title ? local(title.getBoundingClientRect(), origin) : { x: 20, y: 330 - scrollTop, w: this.width - 40, h: 32 };
      const style = getComputedStyle(this.app);
      const textStyle = title ? getComputedStyle(title) : style;
      this.titleSize = title ? parseFloat(textStyle.fontSize) : 26;
      this.titleColor = textStyle.color.match(/[\d.]+/g).slice(0, 3).map(Number);
      this.sourceColor = this.source.titleColor.match(/[\d.]+/g).slice(0, 3).map(Number);
      this.deviceCorners = ['topLeft', 'topRight', 'bottomRight', 'bottomLeft'].map(name =>
        parseFloat(style.getPropertyValue(`--screen-corner-${name}`)) || 22);
      this.deviceRadius = Math.max(...this.deviceCorners);
      const relative = box => ({ x: box.x - this.source.bounds.x, y: box.y - this.source.bounds.y, w: box.w, h: box.h });
      this.sourceArt = relative(this.source.art);
      this.sourceTitle = this.source.title ? relative(this.source.title) : this.targetTitle;
      this.imageHeight = this.width * this.source.imageHeight / this.source.imageWidth;
      return { scrollTop, titleText: title?.textContent || this.source.titleText };
    }

    prepare(opening) {
      this.returning = !opening;
      const { scrollTop, titleText } = this.measure();
      const stage = document.createElement('div');
      stage.className = 'card-transition-stage';
      stage.setAttribute('aria-hidden', 'true');
      stage.appendChild(this.source.header.cloneNode(true));
      const compact = this.source.compact.cloneNode(true);
      stripIds(compact); compact.classList.add('card-background-compact'); stage.appendChild(compact);
      const viewport = document.createElement('div');
      viewport.className = 'card-transition-background';
      const offset = document.createElement('div');
      offset.style.transform = `translateY(${-this.snapshot.scrollTop}px)`;
      offset.appendChild(this.snapshot.pageNode);
      if (this.snapshot.route === 'category') this.snapshot.pageNode.classList.toggle('is-collapsed', Boolean(this.snapshot.compactHeld));
      viewport.appendChild(offset); stage.appendChild(viewport);
      // The real source stays in the background; do not show a duplicate beneath the morph.
      this.sourceVisibility = this.source.element.style.visibility;
      this.source.element.style.visibility = 'hidden';
      const surface = document.createElement('div');
      surface.className = 'card-transition-surface';
      surface.style.width = `${this.width}px`; surface.style.height = `${this.height}px`;
      const body = document.createElement('div');
      body.className = 'card-transition-body';
      body.style.width = `${this.width}px`; body.style.height = `${this.height}px`;
      const page = document.createElement('div');
      page.className = 'card-transition-page';
      page.style.transform = `translateY(${-scrollTop}px)`;
      const clone = this.content.cloneNode(true);
      stripIds(clone); page.appendChild(clone); body.appendChild(page);
      this.copy = clone.querySelector('.detail-copy');
      this.back = clone.querySelector('.detail-back');
      const photo = document.createElement('div');
      photo.className = 'card-transition-photo';
      photo.style.width = `${this.width}px`; photo.style.height = `${this.height}px`;
      const image = document.createElement('img');
      image.alt = ''; image.src = this.source.image;
      image.hidden = !this.source.image;
      image.style.width = `${this.width}px`;
      image.style.height = `${this.imageHeight}px`;
      const shade = document.createElement('div');
      shade.className = 'card-transition-shade';
      photo.appendChild(image); photo.appendChild(shade); body.appendChild(photo);
      const label = document.createElement('div');
      label.className = 'card-transition-title';
      label.textContent = titleText;
      label.style.fontSize = `${this.titleSize}px`;
      label.style.width = `${this.targetTitle.w}px`;
      body.appendChild(label); surface.appendChild(body);
      const extras = document.createElement('div');
      extras.className = 'card-transition-extras';
      for (const item of this.source.extras) {
        stripIds(item.node);
        Object.assign(item.node.style, { position: 'absolute', left: `${item.rect.x - this.source.bounds.x}px`,
          top: `${item.rect.y - this.source.bounds.y}px`, right: 'auto', bottom: 'auto',
          width: `${item.rect.w}px`, height: `${item.rect.h}px`, margin: '0',
          font: item.font, color: item.color, background: item.background, borderRadius: item.radius });
        extras.appendChild(item.node);
      }
      body.appendChild(extras); this.extras = extras;
      this.stage = stage; this.surface = surface; this.body = body;
      this.photo = photo; this.image = image; this.shade = shade; this.label = label;
      this.app.appendChild(stage);
      this.app.appendChild(surface);
      this.app.classList.add('card-transition-active');
      this.lastShape = null;
      this.current = opening ? { ...this.small } : { ...this.full };
      this.draw(this.current);
      // scrollLeft 赋值可能同步布局，等整棵树和首帧样式就位再恢复非零偏移。
      const offsets = this.snapshot.horizontalScroll;
      if (offsets?.some(Boolean)) {
        viewport.querySelectorAll('.film-row,.filter-row,.home-tag-scroll').forEach((row, index) => {
          if (offsets[index]) row.scrollLeft = offsets[index];
        });
      }
    }

    ensureShadow() {
      if (this.shadow) return;
      const shadow = document.createElement('div');
      shadow.className = 'card-transition-shadow';
      shadow.setAttribute('aria-hidden', 'true');
      shadow.style.width = this.width + 'px'; shadow.style.height = this.height + 'px';
      shadow.style.borderRadius = this.deviceCorners.map(corner => corner + 'px').join(' ');
      this.app.appendChild(shadow);
      this.shadow = shadow;
    }

    draw(geometry) {
      if (!this.surface) return;
      this.current = geometry;
      const { x, y, w, h, radius } = geometry;
      const p = clamp(geometry.shape);
      const sx = w / this.width, sy = h / this.height;
      const transform = `translate3d(${x}px,${y}px,0) scale(${sx},${sy})`;
      this.surface.style.transform = transform;
      const corners = this.deviceCorners.map(corner => radius * mix(1, corner / this.deviceRadius, p));
      this.surface.style.borderRadius = `${corners.map(corner => `${corner / sx}px`).join(' ')} / ${corners.map(corner => `${corner / sy}px`).join(' ')}`;
      if (this.returning) {
        this.ensureShadow();
        this.shadow.style.transform = transform;
        this.shadow.style.opacity = String(clamp((1 - Math.min(sx, sy)) / .08) * clamp(p / .18));
      }
      // Counter-scale the page so text and controls never stretch with the card bounds.
      this.body.style.transform = `scale(${geometry.contentScale / sx},${geometry.contentScale / sy})`;
      // During a drag the entire page moves/scales, while its internal layout stays
      // unchanged. Avoid redoing image crops, title colors and opacity on every tick.
      if (p === this.lastShape) return;
      this.lastShape = p;
      this.extras.style.opacity = String((1 - p) * (1 - p));
      if (this.copy) this.copy.style.opacity = String(p * p);
      if (this.back) this.back.style.opacity = String(p * p);
      const art = interpolate(this.sourceArt, this.targetArt, p);
      // 固定溢出裁切框，反向缩放图片和底部渐变，避免逐帧改裁切路径和渐变定位。
      const cropX = Math.max(1, Math.min(this.width, art.w)) / this.width;
      const cropY = Math.max(1, Math.min(this.height, art.h)) / this.height;
      this.photo.style.transform = `translate3d(${art.x}px,${art.y}px,0) scale(${cropX},${cropY})`;
      // Uniform image scale + moving crop, rather than stretching a portrait into a landscape.
      const imageHeight = this.imageHeight;
      const scale = Math.max(art.w / this.width, art.h / imageHeight);
      const px = mix(this.source.imagePosition[0] || .5, .5, p);
      const py = mix(this.source.imagePosition[1] || .5, .25, p);
      this.image.style.transform = `translate3d(${(art.w - this.width * scale) * px / cropX}px,${(art.h - imageHeight * scale) * py / cropY}px,0) scale(${scale / cropX},${scale / cropY})`;
      this.photo.style.opacity = String(this.source.image ? this.hasTargetArt ? 1 : 1 - p : 0);
      this.shade.style.opacity = String(p);
      this.shade.style.transform = `translateY(${art.h / cropY - this.height}px) scaleY(${1 / cropY})`;
      const start = this.sourceTitle;
      const title = interpolate(start, this.targetTitle, p);
      const fontScale = mix(this.source.titleSize / this.titleSize, 1, p);
      this.label.style.transform = `translate3d(${title.x}px,${title.y}px,0) scale(${fontScale})`;
      this.label.style.color = `rgb(${this.titleColor.map((channel, index) => Math.round(mix(this.sourceColor[index], channel, p))).join(',')})`;
      this.label.style.opacity = String(this.hasTargetTitle ? 1 : 1 - p);
      this.label.style.clipPath = p < .5 ? `inset(0 ${Math.max(0, this.targetTitle.w - start.w / fontScale)}px 0 0)` : 'none';
    }

    stop() {
      ++this.revision;
      if (this.watchdog) { clearInterval(this.watchdog); this.watchdog = null; }
      this.spring?.destroy(); this.spring = null;
      if (this.frame) cancelAnimationFrame(this.frame);
      this.frame = null;
    }

    settle(target, closing = false) {
      this.stop();
      const revision = this.revision;
      this.phase = closing ? 'closing' : 'settling';
      const start = { ...this.current };
      const finish = () => {
        if (revision !== this.revision) return;
        ++this.revision;
        this.spring = null;
        if (this.watchdog) { clearInterval(this.watchdog); this.watchdog = null; }
        this.cleanup();
        this.phase = closing ? 'closed' : 'opened';
        if (closing) this.onClose();
        // 打开动画落定后再回调：goDetail 用它把真正的详情渲染推迟到这一刻，
        // 让「放大」在时间上盖住「重建 DOM / 等首包」，动画中途不再被主线程
        // 的 innerHTML 重建打断（否则掉帧，看起来像一帧跳到全屏）。
        else if (typeof this.onOpened === 'function') {
          const render = this.onOpened;
          this.onOpened = null;
          render();
        }
      };
      if (motionPreference?.matches) { finish(); return; }
      // 帧停顿看门狗。真机上（Android 16 / 23113RKC6C）实测打开动画偶尔被
      // 一个 ~2s 的渲染线程停顿整个冻住 —— rAF 断流、渲染进程无长任务、与
      // 舞台里具体哪个图层无关（背景快照/封面/阴影逐一摘除都复现），是外部
      // 在同一条渲染主线程上抢时间。表现就是「点一下、冻住、然后直接变大」。
      // 兜底策略：onUpdate 超过 150ms 没有推进，就不再等——直接画到终态收场，
      // 让「落定即内容」的承诺兑现，而不是冻在半路等线程缓过来再跳。
      let lastUpdate = performance.now();
      this.watchdog = setInterval(() => {
        if (!this.spring || performance.now() - lastUpdate <= 150) return;
        console.warn('[card-transition] 帧停顿，跳到终态');
        const spring = this.spring;
        finish();
        spring.destroy();
      }, 60);
      this.spring = FlipToolkit.spring({
        config: { stiffness: closing ? 500 : 420, damping: closing ? 42 : 39, overshootClamping: true },
        onUpdate: p => {
          if (revision !== this.revision) return;
          lastUpdate = performance.now(); this.draw(interpolate(start, target, clamp(p)));
        },
        onComplete: finish
      });
    }

    open() {
      this.prepare(true);
      this.phase = 'opening';
      this.settle(this.full);
    }

    begin() {
      if (motionPreference?.matches || ['dragging', 'closing', 'closed', 'disposed'].includes(this.phase)) return false;
      if (!this.surface) this.prepare(false);
      this.returning = true;
      this.stop(); this.phase = 'dragging'; this.dragBase = { ...this.current };
      return true;
    }

    drag(dx, dy, progress, edge = false) {
      if (this.phase !== 'dragging') return;
      const p = clamp(progress);
      const scale = 1 - .22 * p;
      const base = this.dragBase;
      const geometry = { x: base.x + dx + base.w * (1 - scale) * .5, y: base.y + dy,
        w: base.w * scale, h: base.h * scale,
        radius: mix(base.radius, this.deviceRadius, clamp(p * 5)), shape: base.shape, contentScale: base.contentScale * scale };
      if (edge) geometry.y = base.y + base.h * (1 - scale) * .5;
      this.pendingGeometry = geometry;
      if (!this.frame) this.frame = requestAnimationFrame(() => {
        this.frame = null; this.draw(this.pendingGeometry);
      });
    }

    predictive(progress, fromRight) {
      this.drag((fromRight ? -1 : 1) * this.width * progress * .48, 0, progress, true);
    }

    flush() {
      if (!this.frame) return;
      cancelAnimationFrame(this.frame); this.frame = null;
      this.draw(this.pendingGeometry);
    }

    cancel() {
      if (this.phase !== 'dragging') return;
      this.flush(); this.settle(this.full);
    }
    close() {
      if (['closing', 'closed', 'disposed'].includes(this.phase)) return;
      this.touch = null;
      if (motionPreference?.matches && !this.surface) { this.phase = 'closed'; this.onClose(); return; }
      if (!this.surface) this.prepare(false);
      this.returning = true;
      this.flush(); this.settle(this.small, true);
    }

    touchStart(event) {
      if (motionPreference?.matches || !['opened', 'settling'].includes(this.phase) || event.touches.length !== 1 ||
          event.target.closest('button,input,.detail-description,#unlock-overlay,#confirm-overlay,#update-overlay') || !this.isDetail()) return;
      const point = event.touches[0];
      const bounds = this.app.getBoundingClientRect();
      const statusInset = parseFloat(getComputedStyle(this.app).getPropertyValue('--status-bar-height')) || 0;
      // Leave the system's status/navigation gestures and side back gestures to Android.
      if (point.clientX < 24 || point.clientX > bounds.right - 24 ||
          point.clientY < bounds.top + statusInset + 24 || point.clientY > bounds.bottom - 24) return;
      this.touch = { x: point.clientX, y: point.clientY, lastY: point.clientY, at: event.timeStamp, velocity: 0, dragging: false };
    }

    touchMove(event) {
      const touch = this.touch;
      if (!touch || event.touches.length !== 1) return;
      const point = event.touches[0];
      const dx = point.clientX - touch.x, dy = point.clientY - touch.y;
      if (!touch.dragging) {
        if (this.scroll.scrollTop > 1) { touch.x = point.clientX; touch.y = point.clientY; return; }
        if (dy <= 10 || dy <= Math.abs(dx) * 1.2) return;
        if (!this.begin()) return;
        touch.dragging = true;
      }
      if (event.cancelable) event.preventDefault();
      const elapsed = event.timeStamp - touch.at;
      if (elapsed > 0) touch.velocity = (point.clientY - touch.lastY) / elapsed;
      touch.at = event.timeStamp; touch.lastY = point.clientY;
      touch.distance = Math.max(0, dy);
      this.drag(dx * .4, touch.distance, touch.distance / (this.height * .55));
    }

    touchEnd(event) {
      const touch = this.touch; this.touch = null;
      if (!touch?.dragging) return;
      this.suppressClickUntil = performance.now() + 400;
      const velocity = event.timeStamp - touch.at < 100 ? touch.velocity : 0;
      if (touch.distance > this.height * .14 || (touch.distance > 35 && velocity > .65)) this.close();
      else this.cancel();
    }

    cleanup() {
      this.source.element.style.visibility = this.sourceVisibility || '';
      if (this.stage?.contains(this.snapshot.pageNode)) this.snapshot.pageNode.remove();
      this.stage?.remove(); this.surface?.remove(); this.shadow?.remove();
      this.stage = null; this.surface = null; this.shadow = null;
      // extras 内的节点由 source 持有，断开父链才能释放详情副本。
      this.extras?.remove();
      this.body = this.copy = this.back = this.photo = this.image = this.shade = this.label = this.extras = null;
      this.app.classList.remove('card-transition-active');
    }

    dispose() {
      motionPreference?.removeListener?.(this.onMotionChange);
      this.onOpened = null;
      this.stop(); this.cleanup(); this.touch = null; this.phase = 'disposed';
      this.app.removeEventListener('touchstart', this.onTouchStart, true);
      this.app.removeEventListener('touchmove', this.onTouchMove, true);
      this.app.removeEventListener('touchend', this.onTouchEnd, true);
      this.app.removeEventListener('touchcancel', this.onTouchCancel, true);
      this.app.removeEventListener('click', this.onClick, true);
    }
  }
  window.HGCardTransition = CardTransition;
})();
