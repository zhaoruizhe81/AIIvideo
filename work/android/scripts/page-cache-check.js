'use strict';
// 用真实路由函数验证节点所有权，避免返回路径悄悄恢复深复制。
const vm = require('node:vm');
const path = require('node:path');
const fs = require('node:fs');
const assert = require('node:assert/strict');
const dir = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const noop = () => {};
const node = route => ({classList:{contains:name => name === route+'-page'}, cloneNode() {throw Error('页面发生深复制');}});
const app = {classList:{toggle:noop},dataset:{}};
const library = node('library'), home = node('home'), settings = node('settings');
const content = {
  firstElementChild:library, get firstChild(){return this.firstElementChild;},
  appendChild(n){this.firstElementChild = n;}, removeChild(){this.firstElementChild = null;},
  querySelectorAll:() => []
};
const state = {route:'library',tab:'library',libraryQuery:'',query:''};
const w = vm.createContext({content,state,scroll:{scrollTop:573},screenSnapshots:{},HG_SOURCE_KEY:'a',
  routeToken:0,listingObserver:null,categoryObserver:null,headerSettings:{},searchInput:{setAttribute:noop},
  LIBRARY_ROUTES:['library','settings'],document:{getElementById:()=>app,querySelectorAll:()=>[]},
  stopBannerAuto:noop,hideSearchHistory:noop,renderLibrary:noop,isBannerRoute:()=>false});
w.window = w;
vm.runInContext(fs.readFileSync(path.join(dir,'app-route.js'),'utf8'),w);
w.updateBackEnabled = noop;
const snapshot = w.captureScreen();
assert.equal(snapshot.pageNode,library);
w.setRoute('settings'); w.mountScreen(settings); w.scroll.scrollTop=0;
w.restoreScreen(snapshot);
assert.equal(content.firstElementChild,library);
assert.equal(w.scroll.scrollTop,573);
w.setRoute('home'); w.mountScreen(home);
w.setRoute('library'); assert.equal(content.firstElementChild,library);
w.setRoute('home'); assert.equal(content.firstElementChild,home);
w.HG_SOURCE_KEY='b'; w.setRoute('library');
assert.notEqual(content.firstElementChild,library);
let cancelled = 0;
w.cancelCategoryWarmup = () => { cancelled++; };
w.setRoute('category');
w.setRoute('category');
w.setRoute('home');
assert.equal(cancelled, 2, '重新选分类或离页时应撤销旧预热');
console.log('页面缓存、返回位置、同源复用和跨源隔离通过');
