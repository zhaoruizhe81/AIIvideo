/**
 * 列表、详情、骨架屏与错误块：一屏内容怎么画出来。
 *
 * <p>2026-10-23 从 app.js 拆出。app.js 4280 行、236 个顶层声明，其中 2435 行没有
 * 一条分节线，改一处得全文搜。这里只搬**顶层函数声明** —— 它们靠提升生效，
 * 搬走不改变任何加载期行为；顶层 `const` 与立即执行的语句仍留在 app.js。
 *
 * <p>classic script，不是模块：函数仍落在同一个全局作用域里，调用点一行没动。
 * app.html 里这七块排在 app.js 之前。
 */
'use strict';

function listingFooter() {
  const listing = state.listing;
  if (listing.error) return '<button type="button" data-retry-listing="1">加载失败，点击重试</button>';
  if (listing.loading) return '<span role="status">正在加载更多…</span>';
  if (listing.refreshing) return '<span role="status">正在更新列表…</span>';
  if (listing.nextPage) return listing.kind === 'tag-list' ? '<span class="listing-sentinel" aria-hidden="true"></span>' : '<span class="listing-sentinel">继续下滑加载更多</span>';
  return '<span>已经到底了</span>';
}

function observeListingEnd() {
  listingObserver?.disconnect();
  if (state.route !== 'listing' || !state.listing?.nextPage || state.listing.loading ||
      state.listing.refreshing || state.listing.error) return;
  const sentinel = content.querySelector('.listing-sentinel');
  if (!sentinel) return;
  if (!listingObserver) {
    listingObserver = new IntersectionObserver(entries => {
      if (entries.some(entry => entry.isIntersecting)) loadMoreListing();
    }, { root: scroll, rootMargin: '0px 0px 320px 0px' });
  }
  listingObserver.observe(sentinel);
}

function updateListingFooter() {
  const footer = content.querySelector('.listing-footer');
  if (!footer) return;
  // 首批可能为空但仍有下一页，追加完成后也要退出空态。
  const page = footer.parentNode;
  const empty = !state.listing.items.length;
  const grid = page.querySelector('.listing-grid');
  if (grid.hidden !== empty) grid.hidden = empty;
  const placeholder = page.querySelector('.empty-state');
  if (placeholder.hidden !== !empty) placeholder.hidden = !empty;
  const markup = listingFooter();
  if (footer.footerMarkup !== markup) { footer.innerHTML = markup; footer.footerMarkup = markup; }
  observeListingEnd();
}

function renderListing() {
  const listing = state.listing;
  if (!listing?.items.length && listing?.refreshing) { renderSkeleton(); return; }
  const tagName = String(listing.label || listing.slug).replace(/^#+/, '');
  // 标签页标题就是标签本身。原来在公开态会拼成「短剧 · XXX」，那是内置源
  // 按短剧/漫剧分标签的写法，别的源套上就是错的。
  const tagTitle = `#${tagName}`;
  const title = listing.kind === 'tag-list' ? tagTitle : listing.kind === 'recommend' ? '精选推荐' : '最新上架';
  const backLabel = listing.kind === 'tag-list' && state.listingReturn?.route === 'tags' ? '返回全部类型' : '返回首页';
  let page = content.querySelector('.listing-page');
  const images = page ? [] : null;
  if (!page) {
    content.innerHTML = `<div class="listing-page"><button class="listing-back" type="button" data-back="1">${icon('back')} <span></span></button>
      <h1></h1><p></p><div class="search-grid listing-grid"></div><div class="empty-state">这个标签下暂无作品</div>
      <div class="listing-footer"></div></div>`;
    page = content.firstElementChild;
  }
  patchText(page.querySelector('.listing-back > span'), backLabel);
  patchText(page.querySelector('h1'), title);
  patchText(page.querySelector('p'), `已显示 ${listing.items.length} 部作品`);
  patchFilmCards(page.querySelector('.listing-grid'), listing.items, images);
  updateListingFooter();
  if (!images) cover.hydrate();
  else if (images.length) cover.hydrateList(images, 6);
}

function detailEpisodeMark(episode, row) {
  const percent = row?.duration > 0 ? Math.max(0, Math.min(99, Math.floor(100 * row.position / row.duration))) : 0;
  const status = row?.completed ? '已看完' : percent ? `已看 ${percent}%` : '';
  const progress = row?.completed ? '<span class="episode-done" aria-hidden="true">✓</span>'
    : percent ? `<span class="episode-progress" aria-hidden="true"><i style="width:${percent}%"></i></span>` : '';
  const downloaded = window.HGDownloads?.lookup(state.detail.id, episode);
  return { label: `第 ${episode} 集${status ? '，' + status : ''}${downloaded ? '，已下载' : ''}`,
    progress: progress + (downloaded ? `<span class="episode-downloaded" aria-hidden="true">${icon('check')}</span>` : '') };
}

function detailEpisodeButton(episode, selected) {
  const mark = detailEpisodeMark(episode, state.detailProgress?.get(episode));
  return `<button type="button" data-episode="${episode}" class="${selected ? 'active' : ''}" aria-current="${selected}" aria-label="${mark.label}">${episode}${mark.progress}</button>`;
}

function detailEpisodeSummary(count, completed) {
  return completed ? `已看完 ${completed} / ${count} 集` : `共 ${count} 集`;
}

function detailChoices(loading, episodes, target) {
  if (loading) return '<div class="detail-loading" role="status">正在获取选集…</div>';
  if (!target) return '';
  const completed = episodes.reduce((sum, number) => sum + (state.detailProgress?.get(number)?.completed ? 1 : 0), 0);
  return `<h2>选集<span class="episode-summary">${detailEpisodeSummary(episodes.length, completed)}</span>
    <button type="button" class="detail-download" data-download="choose" aria-label="下载选集">${icon('update')}下载</button></h2>
    <div class="episode-grid">${episodes.map(number => detailEpisodeButton(number, number === target.episode)).join('')}</div>`;
}

function patchDetailDownloads() {
  if (state.route !== 'detail' || !state.detail) return;
  const grid = content.querySelector('.episode-grid');
  if (!grid) return;
  for (const button of grid.children) {
    const number = Number(button.dataset.episode);
    if (!!button.querySelector('.episode-downloaded') === !!window.HGDownloads.lookup(state.detail.id, number)) continue;
    const mark = detailEpisodeMark(number, state.detailProgress?.get(number));
    button.setAttribute('aria-label', mark.label);
    button.innerHTML = number + mark.progress;
  }
}

function patchDetailChoices(page, previous, next) {
  const { loading, episodes, target, progress } = next;
  if (previous.loading !== loading || previous.episodes.length !== episodes.length ||
      (previous.episodes !== episodes && episodes.some((number, i) => previous.episodes[i] !== number))) {
    page.querySelector('.detail-choices').innerHTML = detailChoices(loading, episodes, target);
    return;
  }
  if (loading || !target || previous.progress === progress) return;
  const buttons = page.querySelector('.episode-grid').children;
  let completed = 0;
  episodes.forEach((number, i) => {
    const selected = number === target.episode;
    if (selected !== (number === previous.target.episode)) {
      buttons[i].classList.toggle('active', selected);
      buttons[i].setAttribute('aria-current', String(selected));
    }
    const row = progress?.get(number);
    if (row?.completed) completed += 1;
    if (previous.progress?.get(number) === row) return;
    const mark = detailEpisodeMark(number, row);
    if (buttons[i].getAttribute('aria-label') === mark.label) return;
    buttons[i].setAttribute('aria-label', mark.label);
    buttons[i].innerHTML = number + mark.progress;
  });
  const summary = page.querySelector('.episode-summary');
  if (summary) patchText(summary, detailEpisodeSummary(episodes.length, completed));
}

function renderDetail() {
  const data = state.detail;
  if (!data) { renderSkeleton(); return; }
  const loading = Boolean(state.detailLoading);
  const page = content.firstElementChild;
  const previous = page?.detailView;
  if (!previous || previous.loading && !loading) window.HGDownloads?.refresh();
  const progress = state.detailProgress;
  // 片单回包只改变按钮。详情和逐集进度都按整份替换，复用上次的集序和续播目标。
  const episodes = previous && previous.rows === data.episodes ? previous.episodes : detailEpisodes(data);
  const target = previous?.episodes === episodes && previous.progress === progress ? previous.target
    : episodes.length ? detailTarget(episodes) : null;
  const next = { loading, rows: data.episodes, episodes, target, progress, cover: data.cover || '' };
  const busy = loading || Boolean(state.detailProgressRequest);
  const preview = !loading && state.feedReturnContext ? detailPreviewPoint(episodes) : 0;
  const point = Math.floor(preview / 1000);
  const previewLabel = preview ? `从预览处继续第 1 集 · ${Math.floor(point / 60)}:${String(point % 60).padStart(2, '0')}` : '';
  const label = loading ? '正在加载…' : !target ? '暂无选集' : `${target.action}第 ${target.episode} 集`;
  const info = loading ? '正在获取内容…' : String(data.episodeLabel ?? '').trim();
  next.score = loading ? '' : String(data.score ?? '').trim();
  const art = () => next.cover || loading ? `<img data-cover="${esc(next.cover)}" alt="">` : '';
  if (previous) {
    if (previous.cover !== next.cover || (!next.cover && previous.loading !== loading)) {
      const host = page.querySelector('.detail-art');
      host.innerHTML = art();
      if (next.cover) cover.loadInto(host.firstElementChild);
    }
    patchText(page.querySelector('.detail-copy h1'), data.title);
    patchText(page.querySelector('.detail-copy p'), info);
    if (previous.score !== next.score) patchText(page.querySelector('.detail-score'), next.score);
    patchText(page.querySelector('.detail-description'), data.description);
    const play = page.querySelector('.detail-play');
    patchText(play, label);
    const resumePreview = page.querySelector('[data-preview-start]');
    if (resumePreview) {
      resumePreview.hidden = !preview;
      patchText(resumePreview, previewLabel);
    }
    if (play.disabled !== (busy || !target)) play.disabled = busy || !target;
    for (const [selector, on] of [['[data-like]', state.liked], ['[data-bookmark]', state.bookmarked]]) {
      const button = page.querySelector(selector);
      if (button.disabled !== loading) button.disabled = loading;
      const pressed = String(Boolean(on));
      if (button.getAttribute('aria-pressed') !== pressed) button.setAttribute('aria-pressed', pressed);
    }
    patchDetailChoices(page, previous, next);
    page.detailView = next;
    return;
  }
  window.AndroidHost?.setDetailMode?.(true);
  content.innerHTML = `<div class="detail-page"><button class="detail-back" type="button" data-back="1">${icon('back')} 返回</button>
    <div class="detail-art">${art()}</div><div class="detail-copy"><h1>${esc(data.title)}</h1>
    <div class="detail-meta"><span class="detail-score">${esc(next.score)}</span><p>${esc(info)}</p></div>
    <p class="detail-description">${esc(data.description || '')}</p>
    <div class="detail-buttons">
      <button class="detail-play" type="button" data-play="1" ${busy || !target ? 'disabled' : ''}>${label}</button>
      <button class="bookmark-button" type="button" data-like="1" aria-label="喜欢" aria-pressed="${Boolean(state.liked)}" ${loading ? 'disabled' : ''}>${icon('heart')}</button>
      <button class="bookmark-button" type="button" data-bookmark="1" aria-label="收藏" aria-pressed="${Boolean(state.bookmarked)}" ${loading ? 'disabled' : ''}>${icon('star')}</button>
    </div>
    <button type="button" data-preview-start ${preview ? '' : 'hidden'}>${previewLabel}</button>
    <div class="detail-choices">${detailChoices(loading, episodes, target)}</div></div></div>`;
  if (content.firstElementChild?.classList?.contains('detail-page')) content.firstElementChild.detailView = next;
  cover.hydrate();
}

function patchText(node, value) {
  const text = String(value ?? '');
  if (node.textContent !== text) node.textContent = text;
}

function skeletonCards(count = 6) {
  let out = '';
  for (let i = 0; i < count; i += 1) {
    out += '<div class="skeleton-card" aria-hidden="true"><div class="skeleton skeleton-poster"></div><div class="skeleton skeleton-card-title"></div></div>';
  }
  return out;
}

function renderSkeleton() {
  if (state.route === 'home') {
    const existing = content.querySelector('.source-loading');
    if (existing) {
      existing.classList.remove('boot-loading');
      existing.textContent = '正在加载片库';
    } else {
      content.innerHTML = '<div class="source-loading" role="status">正在加载片库</div>';
    }
    return;
  }
  content.innerHTML = '<div class="skeleton-home" role="status" aria-label="正在加载内容"><div class="skeleton skeleton-hero"></div><div class="skeleton skeleton-title"></div><div class="skeleton-row"><div class="skeleton skeleton-poster"></div><div class="skeleton skeleton-poster"></div><div class="skeleton skeleton-poster"></div></div><div class="skeleton skeleton-line"></div></div>';
}

function performRetry(retry) {
  if (retry !== 'library') allowCatalogProbe();
  if (retry === 'home') goHome();
  else if (retry === 'category') goCategory(state.tab);
  else if (retry === 'library') refreshLibrary();
  else if (retry === 'search') goSearch(state.query);
  else if (retry === 'listing') openListing(state.listing.kind);
  else if (retry === 'tags') goTags();
  else if (retry === 'tag-list') goTag(state.listing.slug, state.listing.label);
  else if (retry === 'detail') goDetail(state.sourceItem.id);
}

function friendlyError(error) {
  const raw = (error?.message || '').trim();
  const m = raw.toLowerCase();
  if (/找不到\s*spider/.test(m)) {
    return { icon:'gone', title:'当前源缺少脚本', detail:'请重新导入完整的源文件，或切换到其他内容源。', raw:'', source:true };
  }
  if (/404|not found|不存在|查不到/.test(m)) {
    return { icon: 'gone', title: '内容不见了', detail: '这条内容可能已下架，或当前源没有收录它。', raw };
  }
  if (/超时|timeout|timed out/.test(m)) {
    return { icon: 'slow', title: '源站响应太慢', detail: '等的时间有点长，可以稍后再试，或者到设置里换一个源。', raw };
  }
  if (/为空|缺少|no data|invalid|格式|parse|json/.test(m)) {
    return { icon: 'gone', title: '源站返回了看不懂的数据', detail: '多半是源站接口变了或这条内容是空的，可以重试或换个源。', raw };
  }
  return { icon: 'alert', title: '内容加载失败', detail: '请稍后重试，或到设置中切换内容源。', raw };
}

function renderError(error, retry) {
  if (state.route === 'detail') window.AndroidHost?.setDetailMode?.(false);
  // 详情页出错时**必须**留条退路。正常详情页顶部有个「返回」按钮，可出错时整屏
  // 被换成只有「重试」的错误页 —— 那个按钮跟着没了，用户就卡在一屏什么都做不了
  // 的界面上。最典型的触发：换了内容源之后点观看历史里上一个源的条目，那个 id
  // 在新源里查不到，详情必失败。
  const escape = retry === 'detail' ? '<button type="button" data-back="1">返回</button>' : '';
  const proxy = window.hgProxyHint(error?.message || '');
  if (proxy || NETWORK_ERROR_RE.test(error?.message || '')) {
    const hint = proxy || (netCoolingDown() ? '连续请求失败，已暂停自动请求。可以手动重试。' : '请检查网络连接，或稍后重试。');
    content.innerHTML = `<div class="error-state error-state--network" role="alert">
      <div class="error-main">
        ${ERROR_ICONS.network}
        <h1>${proxy ? '系统代理连接失败' : '暂时连不上内容源'}</h1>
      </div>
      <div class="error-footer"><p>${hint}</p>${escape}<button type="button" data-retry="${esc(retry)}">重新尝试</button></div>
    </div>`;
    return;
  }
  const info = friendlyError(error);
  content.innerHTML = `<div class="error-state error-state--network" role="alert">
    <div class="error-main">
      ${ERROR_ICONS[info.icon]}
      <h1>${esc(info.title)}</h1>
    </div>
    <div class="error-footer">
      <p>${esc(info.detail)}</p>
      ${info.raw ? `<p class="error-raw">${esc(info.raw)}</p>` : ''}
      ${escape}${info.source ? '<button type="button" data-source-settings>管理内容源</button>' : `<button type="button" data-retry="${esc(retry)}">重试</button>`}
    </div>
  </div>`;
}
