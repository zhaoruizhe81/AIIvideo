'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const dir = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const requests = [], tasks = [], actions = [];
const w = vm.createContext({console, performance, URL, setTimeout, clearTimeout, HG_SOURCE_KEY:'src1',
  localStorage:{getItem: key => key === 'hgpref:feedrate' ? '1.5' : null, setItem() {}},
  async api(name, args) {
    assert.equal(name, 'episode');
    requests.push(args);
    if (args.episode === 2) throw new Error('https://example.org/private');
    return {url:'https://example.org/' + requests.length + '.mp4'};
  },
  async bridgeCall(action, args) {
    actions.push({action, args});
    if (action === 'offline-list') return {items:tasks};
    if (action === 'offline-add') tasks.push({...args, key:'task-' + args.episode, status:'queued'});
    if (action === 'offline-qualities') return [{height:720}];
    if (action === 'player') return {ok:true};
    return true;
  }
});
w.window = w;
for (const name of ['feed-episodes.js', 'feed-player.js', 'app-playback.js', 'app-offline.js']) {
  vm.runInContext(fs.readFileSync(path.join(dir, name), 'utf8'), w, {filename:name});
}

async function check() {
  const offline = w.HGOffline, detail = {id:'0007', title:'合成视频'};
  assert.equal((await offline.qualities(detail, 1))[0].height, 720);
  assert.equal(actions.at(-1).args.wifi, true);
  const steps = [];
  await assert.rejects(offline.add(detail, [1, 2, 3], true, 720, (i, n) => steps.push([i,n])), /^Error: 1 集添加失败，请检查网络或内容源后重试$/);
  assert.deepEqual(steps, [[1,3], [2,3], [3,3]]);
  assert.deepEqual(tasks.map(t => [t.source,t.id,t.episode,t.wifi,t.height]),
    [['src1','0007',1,true,720], ['src1','0007',3,true,720]]);
  assert.equal(requests.length, 3);
  const first = tasks[0];
  first.status = 'failed';
  await offline.action('resume', [first.key]);
  assert.notEqual(tasks.at(-1).url, first.url);
  assert.equal(requests.length, 4);
  first.status = 'done';
  first.position = 36001;
  first.duration = 82000;
  w.HGDownloads = {lookup: () => first};
  assert.equal(w.__hgNativeEpisode('0007', 1).url, 'offline:task-1');
  assert.equal(requests.length, 4);
  w.HG_SOURCE_KEY = 'src2';
  assert.equal(offline.local('0007', 1), null);
  await offline.play(first);
  const payload = JSON.parse(decodeURIComponent(actions.at(-1).args.id.split('=')[1]));
  assert.deepEqual([payload.source,payload.url,payload.id,payload.start,payload.rate], ['src1','offline:task-1','0007',36001,1.5]);
  assert(!payload.eps && !payload.alts);
  w.api = async () => { w.HG_SOURCE_KEY = 'src3'; return {url:'https://example.org/x.mp4'}; };
  await assert.rejects(offline.add(detail, [1, 3], false, 0), /切换/);
  assert.equal(tasks.length, 3);
  await offline.action('delete', [first.key]);
  assert.equal(actions.at(-1).args.op, 'delete');
  console.log('离线下载通过：探测复用、部分失败、重新取址、优先本地、跨源播放与换源中止');
}
check().catch(error => { console.error(error); process.exitCode = 1; });
