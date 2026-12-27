'use strict';

let bannerChanging = false;
let bannerTimer;

function activeCampaigns() {
  return [];
}
function campaignArtwork(item) {
  return new URL(item.artwork, 'https://appassets.androidplatform.net/assets/').href;
}
function homeSlides() {
  const featured = asArray(state.home?.featured);
  const videos = featured.length ? featured : asArray(state.home?.recommend?.items).slice(0, 5);
  return [...activeCampaigns().map(item => ({ ...item, kind: 'campaign', cover: '' })), ...videos];
}
function campaignSlide(item, index, count) {
  return '<div class="hero-slide hero-campaign" data-index="' + index + '">'
    + '<img class="hero-image campaign-image" src="' + esc(campaignArtwork(item)) + '" alt="">'
    + '<button class="hero-cover-button" type="button" data-open-campaign="' + esc(item.id) + '" aria-label="查看国庆庆祝页"></button>'
    + '<div class="hero-copy"><h2>' + esc(item.title) + '</h2><p>' + esc(item.description || '').split('\n').join('<br>') + '</p>'
    + '<button class="hero-action" type="button" data-open-campaign="' + esc(item.id) + '">' + esc(item.button || '查看庆祝页') + '</button></div>'
    + '<span class="campaign-date">' + esc(item.dateLabel || '') + '</span>'
    + '<div class="hero-index"><b>' + String(index + 1).padStart(2, '0') + '</b> / ' + String(count).padStart(2, '0') + '</div></div>';
}
function goCampaign(item) {
  state.campaignReturn = captureScreen();
  ++routeToken;
  setRoute('campaign');
  state.campaign = item;
  content.innerHTML = '<article class="campaign-page"><button class="campaign-back" type="button" data-back>' + icon('back') + ' 返回首页</button>'
    + '<section class="campaign-poster"><img src="' + esc(campaignArtwork(item)) + '" alt="">'
    + '<div><h1>' + esc(item.title) + '</h1><p>' + esc(item.description || '').split('\n').join('<br>') + '</p><span>' + esc(item.dateLabel || '') + '</span></div></section>'
    + '<section class="campaign-message"><h2>共庆好时光</h2><p>' + esc(item.message || '') + '</p><button type="button" data-back>返回首页</button></section></article>';
  scroll.scrollTop = 0;
}
function isBannerRoute() { return state.route === 'home' || state.route === 'category'; }
function bannerSlides() { return state.route === 'category' ? asArray(state.category?.items).slice(0, 5) : homeSlides(); }
function bannerIndex() { return state.route === 'category' ? state.categoryBanner : state.banner; }
function restoreBannerIndex() {
  const index = Number(content.querySelector('.hero-slide:last-child')?.dataset.index || 0);
  if (state.route === 'category') state.categoryBanner = index;
  else if (state.route === 'home') state.banner = index;
}
function categorySlide(item, index, count) {
  return `<div class="hero-slide" data-index="${index}"><img class="hero-image" data-cover="${esc(item.cover || '')}" alt=""><button class="hero-cover-button" type="button" data-open-id="${esc(item.id)}" aria-label="查看${esc(item.title)}详情"></button><div class="hero-shade"></div><div class="category-spotlight-copy"><h2>${esc(item.title)}</h2><button type="button" data-open-id="${esc(item.id)}">查看作品 ${icon('arrow')}</button></div><div class="hero-index"><b>${String(index + 1).padStart(2, '0')}</b> / ${String(count).padStart(2, '0')}</div></div>`;
}
function stopBannerAuto() {
  clearTimeout(bannerTimer);
  bannerTimer = null;
}
function scheduleBannerAuto() {
  stopBannerAuto();
  if (window.matchMedia?.('(prefers-reduced-motion: reduce)').matches) return;
  if (!isBannerRoute() || document.hidden || bannerSlides().length < 2 || !content.querySelector('.hero')) return;
  const token = routeToken;
  bannerTimer = setTimeout(() => {
    bannerTimer = null;
    if (token !== routeToken || !isBannerRoute() || document.hidden) return;
    const count = bannerSlides().length;
    if (content.querySelector('.hero:focus-within') || scroll.scrollTop > 360) { scheduleBannerAuto(); return; }
    if (count > 1) changeBanner((bannerIndex() + 1) % count, 1, true);
  }, 6500);
}
document.addEventListener('visibilitychange', () => {
  if (document.hidden) stopBannerAuto();
  else scheduleBannerAuto();
});
async function playFeatured(id) {
  const token = routeToken + 1, source = window.HG_SOURCE_KEY;
  const pending = goDetail(id);
  if (state.detailLoading || !detailEpisodes().length) await pending;
  if (!currentDetail(id, token, source) || state.detailLoading || !detailEpisodes().length) return;
  state.playerDetail = { id, source, top:0 };
  feedPlayer.open(id);
}
function syncHeroMark() {
  if (state.route !== 'home') return;
  content.querySelectorAll('[data-hero-save]').forEach(button => {
    const saved = markState(bookmark, button.value);
    button.setAttribute('aria-pressed', String(saved));
    button.setAttribute('aria-label', saved ? '取消收藏' : '收藏');
    button.disabled = !!bookmark.entries.get(button.value)?.writing;
  });
}
function heroSlide(item, index, count) {
  if (!count) return '';
  if (item.kind === 'campaign') return campaignSlide(item, index, count);
  return `<div class="hero-slide" data-index="${index}"><img class="hero-image" data-cover="${esc(item.cover || '')}" alt=""><button class="hero-cover-button" type="button" data-open-id="${esc(item.id || '')}" aria-label="查看${esc(item.title || '作品')}详情"></button><div class="hero-shade"></div>
    <div class="hero-copy"><h2>${esc(item.title || '为你推荐')}</h2><p>${esc(item.episodeLabel || item.description || '')}</p>
    <div class="hero-actions"><button class="hero-action" data-hero-play value="${esc(item.id)}" type="button">${icon('play')} 播放</button>
    <button type="button" data-hero-save value="${esc(item.id)}" aria-label="收藏">${icon('star')}</button>
    <button type="button" data-open-id="${esc(item.id)}">详情 ${icon('arrow')}</button></div></div></div>`;
}
async function changeBanner(targetIndex, direction, automatic = false) {
  const slides = bannerSlides();
  const route = state.route, token = routeToken;
  const hero = content.querySelector('.hero');
  const currentRoute = () => hero.parentNode === content.firstElementChild && state.route === route && routeToken === token && !document.hidden;
  if (!isBannerRoute() || !hero || !slides.length || bannerChanging || targetIndex === bannerIndex()) return;
  stopBannerAuto();
  bannerChanging = true;
  let incoming = null;
  try {
    const item = slides[targetIndex];
    const renderSlide = route === 'category' ? categorySlide : heroSlide;
    const markup = renderSlide(item, targetIndex, slides.length);
    // 没有封面就别去问桥。adapters.js 的选集适配器会给条目 cover: ''，而
    // cover.get('') 会一路走到 Java 的 coverUrl('') —— 它当场抛「无效封面地址：」
    // （冒号后面是空的），被记成一次失败。线上 13 台设备 15 条就是这么来的，
    // 每轮 banner 重报一遍（ms 只有 0~3ms，压根没到网络）。
    const data = item.kind === 'campaign'
      ? campaignArtwork(item)
      : (item.cover ? await cover.get(item.cover) : '');
    if (!currentRoute()) return;
    const latest = bannerSlides();
    if (latest.length !== slides.length || renderSlide(latest[targetIndex], targetIndex, latest.length) !== markup) return;
    const template = document.createElement('template');
    template.innerHTML = markup;
    incoming = template.content.firstElementChild;
    incoming.slideMarkup = markup;
    const image = incoming.querySelector('img');
    if (data && image) image.src = data;
    incoming.style.transform = `translateX(${direction > 0 ? 100 : -100}%)`;
    hero.appendChild(incoming);
    syncHeroMark();
    if (data && image?.decode) await image.decode();
    if (!currentRoute()) { incoming.remove(); return; }
    if (data && image && route === 'home' && item.kind !== 'campaign') cover.applyPalette(image);
    const current = hero.querySelector('.hero-slide:not(:last-child)');
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    if (!currentRoute()) { incoming.remove(); return; }
    incoming.classList.add('animating');
    current.classList.add('animating');
    incoming.style.transform = 'translateX(0)';
    current.style.transform = `translateX(${direction > 0 ? -100 : 100}%)`;
    await new Promise(resolve => setTimeout(resolve, 330));
    if (!currentRoute()) {
      incoming.remove();
      current.classList.remove('animating');
      current.style.transform = '';
      return;
    }
    current.remove();
    incoming.classList.remove('animating');
    incoming.style.transform = '';
    if (route === 'category') state.categoryBanner = targetIndex;
    else state.banner = targetIndex;
    updateBannerDots(hero.nextElementSibling, targetIndex);
  } catch (error) {
    incoming?.remove();
    hero.querySelectorAll('.hero-slide').forEach(slide => { slide.classList.remove('animating'); slide.style.transform = ''; });
    if (!automatic && currentRoute()) toast('封面加载失败，请重试', true);
  }
  finally { bannerChanging = false; scheduleBannerAuto(); }
}
function updateBannerDots(dots, index) {
  Array.from(dots.children).forEach((dot, i) => {
    dot.classList.toggle('active', i === index);
    dot.setAttribute('aria-pressed', String(i === index));
  });
}

function patchBanner(page, slides, index, images) {
  const category = state.route === 'category';
  let hero = page.querySelector('.hero');
  const dots = page.querySelector('.hero-dots');
  const markup = category ? (slides.length ? categorySlide(slides[index], index, slides.length) : '')
    : heroSlide(slides[index] || {}, index, slides.length);
  if ((hero.lastElementChild?.slideMarkup || '') !== markup) {
    // 旧轮播可能还在等解码，换掉容器使旧回调失效。
    if (hero.firstElementChild) {
      const replacement = hero.cloneNode(false);
      hero.replaceWith(replacement);
      hero = replacement;
    }
    hero.innerHTML = markup;
    if (markup) hero.firstElementChild.slideMarkup = markup;
    const image = hero.querySelector('img[data-cover]');
    if (images && image) images.push(image);
  }
  if (hero.hidden !== !markup) hero.hidden = dots.hidden = !markup;
  if (dots.children.length !== slides.length) {
    dots.innerHTML = slides.map((_, i) => `<button type="button" data-slide="${i}" aria-label="第 ${i+1} 张海报"></button>`).join('');
  }
  dots.hidden = slides.length < 2;
  updateBannerDots(dots, index);
  const urls = slides.map(item => item.cover).filter(Boolean);
  const key = JSON.stringify(urls);
  if (page.preloadedSlides !== key) {
    page.preloadedSlides = key;
    urls.forEach(url => cover.get(url).catch(() => {}));
  }
}

function bindBannerGestures(content) {
  let heroTouch;
  let heroSuppressClickUntil = 0;
  let suppressedToken;
  function endGesture(moved) {
    const start = heroTouch;
    heroTouch = null;
    if (!start || start.token !== routeToken || start.route !== state.route) return false;
    if (moved) {
      suppressedToken = routeToken;
      heroSuppressClickUntil = performance.now() + 400;
    }
    scheduleBannerAuto();
    return true;
  }
  content.addEventListener('touchstart', event => {
    if (event.touches.length !== 1) { endGesture(true); return; }
    if (!isBannerRoute() || !event.target.closest('.hero')) return;
    stopBannerAuto();
    const touch = event.touches[0];
    heroTouch = { x: touch.clientX, y: touch.clientY, moved: false, token: routeToken, route: state.route };
  }, { passive: true });
  content.addEventListener('touchmove', event => {
    if (!heroTouch || !event.touches.length) return;
    const touch = event.touches[0];
    heroTouch.moved ||= Math.abs(touch.clientX - heroTouch.x) > 10 || Math.abs(touch.clientY - heroTouch.y) > 10;
  }, { passive: true });
  content.addEventListener('touchend', event => {
    if (!heroTouch) return;
    const touch = event.changedTouches[0];
    const move = touch.clientX - heroTouch.x;
    const vertical = touch.clientY - heroTouch.y;
    if (!endGesture(heroTouch.moved || Math.abs(move) > 10 || Math.abs(vertical) > 10)) return;
    if (Math.abs(move) < 55 || Math.abs(move) <= Math.abs(vertical)) return;
    const count = bannerSlides().length;
    if (count < 2) return;
    const direction = move < 0 ? 1 : -1;
    changeBanner((bannerIndex() + direction + count) % count, direction);
  }, { passive: true });
  content.addEventListener('touchcancel', () => endGesture(true), { passive: true });
  return () => suppressedToken === routeToken && performance.now() < heroSuppressClickUntil;
}
