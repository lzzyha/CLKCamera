package com.lzzyha.rcam.core

/**
 * A self contained mobile web UI for the camera node.
 *
 * It is served from the node itself, so an iPhone can simply open
 * `http://<camera-ip>:8765/ui` in Safari and use the camera without installing
 * anything and without any developer account. Everything is inline: no external
 * assets, no CDN, works on a hotspot with no internet.
 */
object WebUiPage {

    private const val HEAD = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<meta name="theme-color" content="#12081f">
<title>CLK遥控相机 · 相机端</title>
<style>
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;background:#12081f;color:#f2f0f5;font:15px/1.45 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif;padding:env(safe-area-inset-top) 12px env(safe-area-inset-bottom)}
header{display:flex;align-items:center;justify-content:space-between;padding:14px 4px 10px}
.title{font-size:18px;font-weight:700;letter-spacing:.5px}
.pill{font-size:12px;padding:4px 10px;border-radius:999px;background:#3a2a52;color:#c9b8e6}
.pill.on{background:#1d4d3a;color:#7ff0b2}
.pill.off{background:#4a1f30;color:#ff9bb5}
.pill.idle{background:#241540;color:#8d7fa8}
.pills{display:flex;align-items:center;gap:6px}
.card{background:#1b1030;border:1px solid #2c1c49;border-radius:16px;padding:16px;margin-bottom:14px}
.hint{font-size:12px;color:#a496bd;margin-bottom:10px}
input,select,button,a.link{font:inherit}
input#pin{width:100%;padding:14px;border-radius:12px;border:1px solid #3a2a52;background:#120b22;color:#fff;font-size:22px;letter-spacing:8px;text-align:center}
button{border:0;border-radius:12px;padding:13px 16px;background:#2c1c49;color:#f2f0f5;font-weight:600}
button:active{opacity:.75}
button.primary{background:linear-gradient(135deg,#7a2bd6,#c0269a)}
button.ghost{background:#241540;color:#c9b8e6;font-weight:500}
button.danger{background:#5a1b2c;color:#ffb3c4}
button.big{font-size:17px;padding:18px 16px}
button[disabled]{opacity:.45}
.row{display:flex;gap:10px;margin:10px 0}
.row>*{flex:1}
.row.small{align-items:center;font-size:13px;color:#a496bd}
.hidden{display:none!important}
.err{color:#ff8fa8;font-size:13px;min-height:18px;margin-top:8px}
.live{position:relative;border-radius:16px;overflow:hidden;background:#000;aspect-ratio:4/3;display:flex;align-items:center;justify-content:center}
.live img{width:100%;height:100%;object-fit:cover}
.rec{position:absolute;top:10px;left:10px;background:rgba(200,20,60,.85);padding:5px 10px;border-radius:999px;font-size:12px;font-weight:700;letter-spacing:1px}
.stat{font-size:12px;color:#a496bd;margin:6px 2px 12px}
.paused{position:absolute;left:50%;bottom:12px;transform:translateX(-50%);background:rgba(20,10,36,.88);border:1px solid #4a3670;color:#ffc857;padding:6px 14px;border-radius:999px;font-size:12px;white-space:nowrap}
.galleryHead{display:flex;justify-content:space-between;align-items:baseline;margin:16px 2px 8px;font-weight:600}
.muted{font-weight:400;color:#8d7fa8;font-size:12px}
.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px}
.cell{position:relative;aspect-ratio:1;border-radius:10px;overflow:hidden;background:#241540}
.cell img{width:100%;height:100%;object-fit:cover;display:block}
.cell .badge{position:absolute;right:6px;bottom:6px;background:rgba(0,0,0,.6);font-size:11px;padding:2px 6px;border-radius:6px}
.viewer{position:fixed;inset:0;background:#0b0616;display:flex;flex-direction:column;padding:env(safe-area-inset-top) 12px env(safe-area-inset-bottom);z-index:50}
.viewerBar{display:flex;justify-content:space-between;align-items:center;padding:12px 2px;font-size:13px;color:#c9b8e6}
.vbody{flex:1;display:flex;align-items:center;justify-content:center;overflow:hidden;touch-action:pan-y;user-select:none;-webkit-user-select:none}
.vbody img,.vbody video{max-width:100%;max-height:100%;border-radius:12px}
a.link{display:flex;align-items:center;justify-content:center;text-decoration:none;border-radius:12px;padding:13px 16px;font-weight:600;background:linear-gradient(135deg,#7a2bd6,#c0269a);color:#fff}
.toast{position:fixed;left:50%;bottom:calc(24px + env(safe-area-inset-bottom));transform:translateX(-50%);background:rgba(40,24,66,.96);border:1px solid #4a3670;padding:10px 18px;border-radius:999px;font-size:13px;z-index:99}
.cell.sel{outline:3px solid #e0399b;outline-offset:-3px}
.cell .tick{position:absolute;left:6px;top:6px;width:22px;height:22px;border-radius:999px;border:2px solid rgba(255,255,255,.85);background:rgba(0,0,0,.35);color:#fff;font-size:13px;line-height:18px;text-align:center;display:none}
.cell.sel .tick{display:block;background:#e0399b;border-color:#fff}
button.mini{flex:0 0 auto;padding:7px 12px;font-size:12px;border-radius:999px;background:#241540;color:#c9b8e6;font-weight:500}
button.chip{flex:0 0 auto;padding:7px 12px;font-size:12px;border-radius:999px;background:#241540;color:#c9b8e6;font-weight:500}
button.chip.on{background:#ffc857;color:#241540;font-weight:700}
.row.small span.pills{display:flex;gap:6px;flex-wrap:wrap;flex:1}
#tune .row.small{gap:8px;flex-wrap:wrap}
#tune .row.small>span:first-child{flex:0 0 64px;color:#a496bd}
input[type=range]{accent-color:#ffc857}
.galleryHead .tools{display:flex;align-items:center;gap:8px}
.selbar{position:fixed;left:12px;right:12px;bottom:calc(12px + env(safe-area-inset-bottom));display:flex;gap:8px;background:rgba(30,17,52,.97);border:1px solid #4a3670;border-radius:16px;padding:10px;z-index:60}
.selbar button{flex:1;padding:12px 6px;font-size:14px}
</style>
</head>
<body>
<header>
  <div class="title">CLK遥控相机</div>
  <div class="pills">
    <div id="remotePill" class="pill idle">遥控器未连接</div>
    <div id="pill" class="pill off">未连接</div>
  </div>
</header>

<section id="main" class="hidden">
  <div class="live">
    <img id="live" alt="实时预览">
    <div id="recBadge" class="rec hidden">REC 00:00</div>
    <div id="pausedBadge" class="paused hidden">录像中 · 预览暂停</div>
  </div>
  <div class="row">
    <button id="shoot" class="primary big">拍照</button>
    <button id="recBtn" class="big">开始录像</button>
  </div>
  <div id="stat" class="stat">—</div>
  <div class="row small">
    <label>帧率 <select id="fps"><option>5</option><option selected>10</option><option>15</option><option>20</option></select></label>
    <button id="refresh" class="ghost">刷新</button>
    <button id="tuneToggle" class="ghost">调校 ▾</button>
  </div>
  <div id="tune" class="card hidden">
    <div class="hint">点预览画面 = 对焦测光 · 长按画面 = 锁定曝光对焦</div>
    <div class="row small"><span>变焦</span><span id="zoomBtns" class="pills"></span></div>
    <div class="row small">
      <span>曝光 <b id="evVal">0</b></span>
      <input id="ev" type="range" min="-2" max="2" step="0.5" value="0" style="flex:1">
      <button id="focusCancel" class="mini">解除对焦锁定</button>
    </div>
    <div class="row small"><span>拍照画质</span><span id="pqBtns" class="pills"></span></div>
    <div class="row small"><span>录像画质</span><span id="qBtns" class="pills"></span></div>
    <div class="row small"><span>录像帧率</span><span id="vfBtns" class="pills"></span></div>
    <div class="row small"><span>防抖</span><span id="stabBtns" class="pills"></span></div>
    <div class="row small"><span>白平衡</span><span id="wbBtns" class="pills"></span></div>
    <div class="row small"><span>网格</span><span id="gridBtns" class="pills"></span><span>水平仪</span><span id="levelBtns" class="pills"></span></div>
    <div class="row small"><span>延时间隔</span><span id="tlBtns" class="pills"></span><button id="tlToggle" class="mini">开始延时</button></div>
    <div class="row small"><span>循环分段</span><span id="loopBtns" class="pills"></span></div>
    <div class="row small"><span>循环容量</span><span id="quotaBtns" class="pills"></span><button id="loopToggle" class="mini">开始循环</button></div>
    <div id="loopStat" class="hint"></div>
  </div>
  <div class="galleryHead"><span>相册</span><span class="tools"><span id="count" class="muted"></span><button id="selMode" class="mini">多选</button></span></div>
  <div id="ghint" class="hint hidden">现在只显示本机拍的。到相机 App 里允许「照片和视频」权限，这里就会列出整个图库。</div>
  <div id="grid" class="grid"></div>
  <div class="row"><button id="more" class="ghost hidden">加载更多</button></div>
</section>

<div id="selbar" class="selbar hidden">
  <button id="selCancel" class="ghost">取消</button>
  <button id="selDl" class="primary">下载</button>
  <button id="selDel" class="danger">删除</button>
</div>

<div id="viewer" class="viewer hidden">
  <div class="viewerBar"><span id="vname">预览</span><button id="vclose" class="ghost">关闭</button></div>
  <div id="vbody" class="vbody"></div>
  <div class="row"><a id="vdl" class="link" download>下载到本机</a><button id="vdel" class="danger">删除</button></div>
  <div class="hint">左右滑动切换上一张 / 下一张 · iOS 上图片和视频也可以长按直接存到相册</div>
</div>
<div id="toast" class="toast hidden"></div>
"""

    private const val SCRIPT = """
<script>
var base = location.origin;
/* The camera injects its token when serving this page, so opening /ui is enough:
   no pairing code to type on a desktop browser. Old ?t= / ?c= links still work. */
var token = '__RCAM_TOKEN__';
if (token.indexOf('__RCAM') === 0) token = '';
var query = new URLSearchParams(location.search);
var urlToken = query.get('t') || '';
if (urlToken) token = urlToken;
if (!token) token = localStorage.getItem('rcam.token') || '';
if (token) localStorage.setItem('rcam.token', token);
var items = [];
var viewerIndex = -1;
var offset = 0;
var total = 0;
var selecting = false;
var selected = {};
var recStartAt = 0;
var statusTimer = null;
var recTimer = null;
var currentId = '';
var tuneOpen = false;
var pollTick = 0;
var tuneSettings = null;
var tuneCamera = null;
var tuneBusy = false;

function el(id){ return document.getElementById(id); }
function toast(msg){
  var n = el('toast');
  n.textContent = msg;
  n.classList.remove('hidden');
  clearTimeout(n.t);
  n.t = setTimeout(function(){ n.classList.add('hidden'); }, 1800);
}
function authHeaders(extra){
  var h = extra || {};
  if (token) h['X-RCam-Token'] = token;
  return h;
}
function api(path, opt){
  opt = opt || {};
  opt.headers = authHeaders(opt.headers || {});
  return fetch(base + path, opt).then(function(r){
    if (r.status === 401) { logout(); throw new Error('unauthorized'); }
    return r;
  });
}
function mediaUrl(path, withToken){
  var sep = path.indexOf('?') >= 0 ? '&' : '?';
  return base + path + (withToken ? sep + 't=' + encodeURIComponent(token) : '');
}

function showMain(){
  el('main').classList.remove('hidden');
  el('pill').textContent = '已连接';
  el('pill').className = 'pill on';
  startPreview();
  pollStatus();
  statusTimer = setInterval(pollStatus, 2000);
  loadMedia(true);
}
/* A rotated token is the only way to land here: ask the camera for a fresh page,
   which carries a fresh token. */
function logout(){
  token = '';
  localStorage.removeItem('rcam.token');
  clearInterval(statusTimer);
  clearInterval(recTimer);
  stopPreview();
  el('live').removeAttribute('src');
  el('pill').textContent = '未连接';
  el('pill').className = 'pill off';
  el('recBadge').classList.add('hidden');
  toast('连接已失效，正在重新连接…');
  setTimeout(function(){ location.reload(); }, 800);
}
var previewTimer = null;
function previewInterval(){
  var fps = parseInt(el('fps').value, 10) || 10;
  return Math.max(120, Math.round(1000 / fps));
}
function stopPreview(){
  if (previewTimer) { clearTimeout(previewTimer); previewTimer = null; }
}
function startPreview(){
  stopPreview();
  schedulePreview(0);
}
function schedulePreview(delay){
  stopPreview();
  previewTimer = setTimeout(loadPreview, delay);
}
/* iOS Safari cannot render multipart/x-mixed-replace in <img>, so poll single JPEGs. */
function loadPreview(){
  if (!token) return;
  if (el('main').classList.contains('hidden')) return;
  // No point hammering the node while its encoder owns the sensor: poll slowly and let
  // the paused badge explain the still frame. Normal cadence resumes the moment it stops.
  if (!el('pausedBadge').classList.contains('hidden')) { schedulePreview(2500); return; }
  var url = mediaUrl('/api/v1/preview.jpg?ts=' + Date.now(), true);
  var probe = new Image();
  probe.onload = function(){
    el('live').src = url;
    schedulePreview(previewInterval());
  };
  probe.onerror = function(){ schedulePreview(1500); };
  probe.src = url;
}
function cleanUrl(){
  // 地址栏里的配对码/token 用完就抹掉，避免书签或截图泄露
  try { history.replaceState(null, '', location.pathname); } catch (e) {}
}
function pollStatus(){
  api('/api/v1/status').then(function(r){ return r.json(); }).then(function(s){
    var rec = s.state === 'recording';
    var looping = !!s.loopActive;
    var timing = !!s.intervalActive;
    el('shoot').disabled = looping;
    el('recBtn').textContent = looping ? '停止循环' : (rec ? '停止录像' : '开始录像');
    el('recBtn').className = (rec || looping) ? 'primary big' : 'big';
    if (looping) {
      el('recBadge').classList.remove('hidden');
      el('recBadge').textContent = '循环 · ' + (s.loopSegments || 0) + ' 段';
      clearInterval(recTimer);
      recTimer = null;
    } else {
      el('recBadge').classList.toggle('hidden', !rec);
      if (rec) {
        recStartAt = Date.now() - (s.recordingMs || 0);
        tickRec();
      } else {
        clearInterval(recTimer);
        recTimer = null;
      }
    }
    // This HAL pauses the remote JPEG stream while the encoder owns the sensor.
    // Say so instead of leaving a stale frame that looks live.
    var paused = (rec || looping) && s.previewLive === false;
    el('pausedBadge').classList.toggle('hidden', !paused);
    el('loopStat').textContent = looping
      ? ('循环中 · 每段 ' + s.loopSec + 's · 已存 ' + (s.loopSegments || 0) + ' 段，存满自动覆盖最旧')
      : (timing ? ('延时中 · 已拍 ' + (s.intervalCount || 0) + ' 张') : '');
    el('tlToggle').textContent = timing ? '停止延时' : '开始延时';
    el('loopToggle').textContent = looping ? '停止循环' : '开始循环';
    if (tuneOpen && (++pollTick % 3 === 0)) refreshCam();
    var parts = [];
    if (s.battery >= 0) parts.push('电量 ' + s.battery + '%');
    if (s.storageFreeBytes) parts.push('剩余 ' + (s.storageFreeBytes / 1073741824).toFixed(1) + ' GB');
    parts.push(looping ? '循环录像' : (timing ? '延时拍摄' : (rec ? '正在录像' : '待机')));
    if (s.lastError) parts.push(s.lastError);
    el('ghint').classList.toggle('hidden', s.galleryAvailable !== false);
    el('stat').textContent = parts.join(' · ');
    var rc = s.remoteCount || 0;
    el('remotePill').textContent = rc > 0 ? '遥控器已连接' : '遥控器未连接';
    el('remotePill').className = 'pill ' + (rc > 0 ? 'on' : 'idle');
  }).catch(function(){});
}
function tickRec(){
  if (recTimer) return;
  recTimer = setInterval(function(){
    var sec = Math.max(0, Math.floor((Date.now() - recStartAt) / 1000));
    var mm = ('0' + Math.floor(sec / 60)).slice(-2);
    var ss = ('0' + (sec % 60)).slice(-2);
    el('recBadge').textContent = 'REC ' + mm + ':' + ss;
  }, 500);
}
function shoot(){
  el('shoot').disabled = true;
  api('/api/v1/photo', {method: 'POST'}).then(function(r){
    if (!r.ok) throw new Error('busy');
    return r.json();
  }).then(function(j){
    toast('已拍照');
    loadMedia(true);
  }).catch(function(){
    toast('拍照失败（录像中不能拍照）');
  }).then(function(){ el('shoot').disabled = false; });
}
function toggleRecord(){
  var label = el('recBtn').textContent;
  var path = label === '停止循环' ? '/api/v1/loop/stop'
    : (label === '停止录像' ? '/api/v1/record/stop' : '/api/v1/record/start');
  var stopping = path !== '/api/v1/record/start';
  api(path, {method: 'POST'}).then(function(r){ return r.json(); }).then(function(j){
    if (j.error) throw j.error;
    toast(stopping ? '已停止' : '开始录像');
    pollStatus();
    if (stopping) loadMedia(true);
  }).catch(function(e){ toast((e && e.message) || '操作失败，稍后再试'); });
}
function errOf(j){ return (j && j.error && j.error.message) || '操作失败'; }
function postJson(path, obj){
  return api(path, {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(obj || {})})
    .then(function(r){ return r.json(); });
}
function loadMedia(reset){
  if (reset) { offset = 0; items = []; el('grid').innerHTML = ''; }
  return api('/api/v1/media?offset=' + offset + '&limit=30').then(function(r){ return r.json(); }).then(function(j){
    total = j.total || 0;
    (j.items || []).forEach(function(it){
      items.push(it);
      el('grid').appendChild(cell(it));
    });
    offset = items.length;
    el('count').textContent = '共 ' + total + ' 项';
    el('more').classList.toggle('hidden', offset >= total);
  }).catch(function(e){
    el('grid').innerHTML = '<div class="hint">相册加载失败：' + (e && e.message ? e.message : '请重新配对') + '</div>';
  });
}
function cell(it){
  var d = document.createElement('div');
  d.className = 'cell';
  var img = document.createElement('img');
  img.loading = 'lazy';
  img.src = mediaUrl(it.thumbUrl, true);
  img.onerror = function(){
    img.style.display = 'none';
    d.textContent = it.type === 'video' ? '▶' : '🖼';
    d.style.display = 'flex';
    d.style.alignItems = 'center';
    d.style.justifyContent = 'center';
    d.style.fontSize = '26px';
  };
  d.appendChild(img);
  var tick = document.createElement('div');
  tick.className = 'tick';
  tick.textContent = '✓';
  d.appendChild(tick);
  d.dataset.id = it.id;
  if (it.type === 'video') {
    var b = document.createElement('div');
    b.className = 'badge';
    b.textContent = it.durationMs ? (it.durationMs / 1000).toFixed(0) + 's' : '视频';
    d.appendChild(b);
  }
  d.onclick = function(){
    if (selecting) {
      if (selected[it.id]) delete selected[it.id]; else selected[it.id] = true;
      d.classList.toggle('sel');
      updateSelBar();
      return;
    }
    openViewer(it);
  };
  return d;
}
function openViewer(it){
  for (var i = 0; i < items.length; i++) {
    if (items[i].id === it.id) { viewerIndex = i; break; }
  }
  renderViewer();
  el('viewer').classList.remove('hidden');
}
function renderViewer(){
  var it = items[viewerIndex];
  if (!it) { closeViewer(); return; }
  currentId = it.id;
  el('vname').textContent = it.name + '  ' + (viewerIndex + 1) + ' / ' + items.length;
  var body = el('vbody');
  body.innerHTML = '';
  if (it.type === 'video') {
    var v = document.createElement('video');
    v.src = mediaUrl(it.fileUrl, true);
    v.controls = true;
    v.autoplay = true;
    v.playsInline = true;
    body.appendChild(v);
  } else {
    var i = document.createElement('img');
    i.src = mediaUrl(it.fileUrl, true);
    body.appendChild(i);
    preloadAround();
  }
  var dl = el('vdl');
  dl.href = mediaUrl(it.fileUrl, true);
  dl.setAttribute('download', it.name);
}
function preloadAround(){
  [viewerIndex - 1, viewerIndex + 1].forEach(function(n){
    if (n < 0 || n >= items.length || items[n].type === 'video') return;
    var im = new Image();
    im.src = mediaUrl(items[n].fileUrl, true);
  });
}
function stepViewer(delta){
  var n = viewerIndex + delta;
  if (n < 0) { toast('已经是第一张'); return; }
  if (n >= items.length) {
    if (offset < total) {
      loadMedia(false).then(function(){
        if (n < items.length) { viewerIndex = n; renderViewer(); return; }
        toast('已经是最后一张');
      });
      return;
    }
    toast('已经是最后一张');
    return;
  }
  viewerIndex = n;
  renderViewer();
}
function closeViewer(){
  el('vbody').innerHTML = '';
  el('viewer').classList.add('hidden');
  viewerIndex = -1;
}
function setSelecting(on){
  selecting = on;
  selected = {};
  el('selMode').textContent = on ? '完成' : '多选';
  el('selbar').classList.toggle('hidden', !on);
  var nodes = el('grid').querySelectorAll('.cell');
  for (var i = 0; i < nodes.length; i++) nodes[i].classList.remove('sel');
  updateSelBar();
}
function updateSelBar(){
  var n = Object.keys(selected).length;
  el('selDl').textContent = n ? '下载 (' + n + ')' : '下载';
  el('selDel').textContent = n ? '删除 (' + n + ')' : '删除';
  el('selDl').disabled = n === 0;
  el('selDel').disabled = n === 0;
}
function downloadSelected(){
  var ids = Object.keys(selected);
  if (!ids.length) return;
  toast('打包下载 ' + ids.length + ' 项…');
  location.href = mediaUrl('/api/v1/media.zip?ids=' + encodeURIComponent(ids.join(',')), true);
}
function deleteSelected(){
  var ids = Object.keys(selected);
  if (!ids.length) return;
  if (!confirm('删除选中的 ' + ids.length + ' 项？删除后不可恢复')) return;
  var failed = 0;
  var chain = Promise.resolve();
  ids.forEach(function(id){
    chain = chain.then(function(){
      return api('/api/v1/media/' + encodeURIComponent(id), {method: 'DELETE'})
        .then(function(r){ if (!r.ok) failed++; })
        .catch(function(){ failed++; });
    });
  });
  chain.then(function(){
    toast(failed ? '已删除，' + failed + ' 项失败' : '已删除 ' + ids.length + ' 项');
    setSelecting(false);
    loadMedia(true);
  });
}
function deleteCurrent(){
  if (!currentId) return;
  if (!confirm('删除 ' + ((items[viewerIndex] || {}).name || currentId) + ' ？')) return;
  api('/api/v1/media/' + encodeURIComponent(currentId), {method: 'DELETE'}).then(function(r){
    if (!r.ok) throw new Error('fail');
    toast('已删除');
    closeViewer();
    loadMedia(true);
  }).catch(function(){ toast('删除失败'); });
}

/* ---------- tuning panel: zoom / focus / EV / recording settings / loop ---------- */
function markChip(id, value){
  var box = el(id);
  if (!box) return;
  var nodes = box.querySelectorAll('.chip');
  for (var i = 0; i < nodes.length; i++) {
    nodes[i].classList.toggle('on', nodes[i].dataset.v === String(value));
  }
}
function chipGroup2(id, opts, current, onPick){
  var box = el(id);
  if (!box) return;
  box.innerHTML = '';
  opts.forEach(function(o){
    var b = document.createElement('button');
    b.className = 'chip' + (String(o.v) === String(current) ? ' on' : '');
    b.textContent = o.t;
    b.dataset.v = o.v;
    b.onclick = function(){ onPick(o.v); };
    box.appendChild(b);
  });
}
function loadTune(){
  if (tuneBusy) return;
  tuneBusy = true;
  Promise.all([
    api('/api/v1/settings').then(function(r){ return r.json(); }),
    api('/api/v1/camera').then(function(r){ return r.json(); })
  ]).then(function(a){
    tuneSettings = a[0];
    tuneCamera = a[1];
    renderTune();
  }).catch(function(){}).then(function(){ tuneBusy = false; });
}
function refreshCam(){
  api('/api/v1/camera').then(function(r){ return r.json(); }).then(function(c){
    tuneCamera = c;
    renderZoom();
    if (!evDragging) syncEv(c);
  }).catch(function(){});
}
function renderZoom(){
  var c = tuneCamera;
  if (!c) return;
  var targets = [];
  if (c.zoomMin < 0.95) targets.push(Math.round(c.zoomMin * 10) / 10);
  targets.push(1);
  if (c.zoomMax >= 1.9) targets.push(2);
  var cur = c.zoom;
  var nearest = targets[0];
  targets.forEach(function(t){ if (Math.abs(t - cur) < Math.abs(nearest - cur)) nearest = t; });
  chipGroup2('zoomBtns', targets.map(function(t){
    return {v: t, t: (t === Math.round(t) ? t : t.toFixed(1)) + 'x'};
  }), nearest, function(v){
    postJson('/api/v1/zoom', {ratio: v}).then(function(j){
      if (j.error) { toast(errOf(j)); return; }
      refreshCam();
    }).catch(function(){ toast('变焦失败'); });
  });
}
var evDragging = false;
function syncEv(c){
  var r = el('ev');
  r.min = c.evMin;
  r.max = c.evMax;
  r.disabled = (c.evMin === c.evMax);
  r.value = c.ev;
  el('evVal').textContent = (c.ev > 0 ? '+' : '') + c.ev;
  el('focusCancel').textContent = c.focusLocked ? '已锁定 · 点按解除' : '解除对焦锁定';
}
function renderTune(){
  var s = tuneSettings, c = tuneCamera;
  if (!s || !c) return;
  renderZoom();
  syncEv(c);
  chipGroup2('pqBtns', [{v: 85, t: '标准'}, {v: 92, t: '高清'}, {v: 100, t: '最高'}], s.photoQuality, function(v){ putSetting({photoQuality: v}); });
  chipGroup2('qBtns', [{v: 'HD', t: '720p'}, {v: 'FHD', t: '1080p'}, {v: 'UHD', t: '4K'}], s.videoQuality, function(v){ putSetting({videoQuality: v}); });
  chipGroup2('vfBtns', [{v: 30, t: '30fps'}, {v: 60, t: '60fps'}], s.videoFps, function(v){ putSetting({videoFps: v}); });
  chipGroup2('stabBtns', [{v: true, t: '开'}, {v: false, t: '关'}], s.stabilization, function(v){ putSetting({stabilization: v}); });
  chipGroup2('wbBtns', [{v: 'AUTO', t: '自动'}, {v: 'DAYLIGHT', t: '日光'}, {v: 'CLOUDY', t: '阴天'}, {v: 'INCANDESCENT', t: '白炽'}, {v: 'FLUORESCENT', t: '荧光'}], s.whiteBalance, function(v){ putSetting({whiteBalance: v}); });
  chipGroup2('gridBtns', [{v: true, t: '开'}, {v: false, t: '关'}], c.grid, function(v){ postOverlay({grid: v}); });
  chipGroup2('levelBtns', [{v: true, t: '开'}, {v: false, t: '关'}], c.level, function(v){ postOverlay({level: v}); });
  chipGroup2('tlBtns', [{v: 2, t: '2s'}, {v: 5, t: '5s'}, {v: 10, t: '10s'}, {v: 30, t: '30s'}], Math.max(2, s.intervalSec), function(v){
    putSetting({intervalSec: v});
    if (c.intervalActive) postJson('/api/v1/interval/start', {sec: v}).catch(function(){});
  });
  chipGroup2('loopBtns', [{v: 0, t: '关'}, {v: 60, t: '1分'}, {v: 180, t: '3分'}, {v: 300, t: '5分'}], s.loopSec, function(v){
    putSetting({loopSec: v});
    if (v === 0 && c.loopActive) postJson('/api/v1/loop/stop', {}).catch(function(){});
  });
  chipGroup2('quotaBtns', [{v: 1024, t: '1GB'}, {v: 2048, t: '2GB'}, {v: 4096, t: '4GB'}, {v: 8192, t: '8GB'}], s.loopMaxMb, function(v){ putSetting({loopMaxMb: v}); });
  el('tlToggle').textContent = c.intervalActive ? '停止延时' : '开始延时';
  el('loopToggle').textContent = c.loopActive ? '停止循环' : '开始循环';
}
function putSetting(obj){
  api('/api/v1/settings', {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(obj)})
    .then(function(r){ return r.json(); })
    .then(function(s){
      if (s.error) { toast(errOf(s)); return; }
      tuneSettings = s;
      renderTune();
      toast('已应用');
    }).catch(function(){ toast('设置失败'); });
}
function postOverlay(obj){
  postJson('/api/v1/overlay', obj).then(function(j){
    if (j.error) { toast(errOf(j)); return; }
    tuneCamera.grid = j.grid;
    tuneCamera.level = j.level;
    markChip('gridBtns', j.grid);
    markChip('levelBtns', j.level);
    toast('已应用');
  }).catch(function(){ toast('设置失败'); });
}
el('tuneToggle').onclick = function(){
  tuneOpen = !tuneOpen;
  el('tune').classList.toggle('hidden', !tuneOpen);
  el('tuneToggle').textContent = tuneOpen ? '调校 ▴' : '调校 ▾';
  if (tuneOpen) loadTune();
};
el('ev').addEventListener('input', function(){
  evDragging = true;
  var v = parseFloat(el('ev').value);
  el('evVal').textContent = (v > 0 ? '+' : '') + v;
});
el('ev').addEventListener('change', function(){
  evDragging = false;
  var v = parseFloat(el('ev').value);
  postJson('/api/v1/ev', {ev: v}).then(function(j){
    if (j.error) { toast(errOf(j)); refreshCam(); return; }
    el('evVal').textContent = (j.ev > 0 ? '+' : '') + j.ev;
  }).catch(function(){ toast('曝光调节失败'); });
});
el('focusCancel').onclick = function(){
  postJson('/api/v1/focus/cancel', {}).then(function(){
    toast('已解除对焦锁定');
    refreshCam();
  }).catch(function(){ toast('操作失败'); });
};
el('tlToggle').onclick = function(){
  var active = el('tlToggle').textContent === '停止延时';
  var path = active ? '/api/v1/interval/stop' : '/api/v1/interval/start';
  var body = active ? {} : {sec: tuneSettings ? Math.max(2, tuneSettings.intervalSec) : 5};
  postJson(path, body).then(function(j){
    if (j.error) { toast(errOf(j)); return; }
    toast(active ? '已停止延时' : '开始延时拍摄');
    loadTune();
    pollStatus();
  }).catch(function(){ toast('操作失败'); });
};
el('loopToggle').onclick = function(){
  var active = el('loopToggle').textContent === '停止循环';
  var path = active ? '/api/v1/loop/stop' : '/api/v1/loop/start';
  postJson(path, {}).then(function(j){
    if (j.error) { toast(errOf(j)); return; }
    toast(active ? '已停止循环' : '开始循环录像');
    loadTune();
    pollStatus();
    if (active) loadMedia(true);
  }).catch(function(){ toast('操作失败'); });
};
/* Tap the preview to focus/meter; long-press locks AE/AF. Coordinates are normalized
   against the displayed image, which the node maps onto the sensor. */
(function(){
  var live = el('live');
  var pressTimer = null, longFired = false, sx = 0, sy = 0;
  function point(e){
    var r = live.getBoundingClientRect();
    var t = (e.touches && e.touches[0]) || (e.changedTouches && e.changedTouches[0]) || e;
    return {x: (t.clientX - r.left) / r.width, y: (t.clientY - r.top) / r.height};
  }
  function sendFocus(p, lock){
    postJson('/api/v1/focus', {x: Math.max(0, Math.min(1, p.x)), y: Math.max(0, Math.min(1, p.y)), lock: lock})
      .then(function(j){
        if (j.error) { toast(errOf(j)); return; }
        toast(lock ? '已锁定曝光对焦' : '对焦测光');
        refreshCam();
      }).catch(function(){ toast('对焦失败'); });
  }
  live.addEventListener('touchstart', function(e){
    if (!e.touches || e.touches.length !== 1) return;
    longFired = false;
    var p = point(e);
    sx = p.x; sy = p.y;
    pressTimer = setTimeout(function(){ longFired = true; sendFocus(p, true); }, 550);
  }, {passive: true});
  live.addEventListener('touchmove', function(e){
    if (!pressTimer) return;
    var p = point(e);
    if (Math.abs(p.x - sx) > 0.04 || Math.abs(p.y - sy) > 0.04) {
      clearTimeout(pressTimer); pressTimer = null;
    }
  }, {passive: true});
  live.addEventListener('touchend', function(e){
    if (pressTimer) { clearTimeout(pressTimer); pressTimer = null; }
    if (longFired) { longFired = false; return; }
    if (!e.changedTouches || !e.changedTouches.length) return;
    sendFocus(point(e), false);
  }, {passive: true});
  live.addEventListener('click', function(e){
    if (e.sourceCapabilities && e.sourceCapabilities.firesTouchEvents) return;
    sendFocus(point(e), false);
  });
  live.addEventListener('contextmenu', function(e){ e.preventDefault(); });
})();

el('shoot').onclick = shoot;
el('recBtn').onclick = toggleRecord;
el('refresh').onclick = function(){ loadMedia(true); };
el('more').onclick = function(){ loadMedia(false); };
el('vclose').onclick = closeViewer;
el('vdel').onclick = deleteCurrent;
(function(){
  var sx = 0, sy = 0, active = false;
  var body = el('vbody');
  body.addEventListener('touchstart', function(e){
    if (!e.touches || e.touches.length !== 1) { active = false; return; }
    sx = e.touches[0].clientX; sy = e.touches[0].clientY; active = true;
  }, {passive: true});
  body.addEventListener('touchend', function(e){
    if (!active) return;
    active = false;
    if (!e.changedTouches || !e.changedTouches.length) return;
    var it = items[viewerIndex];
    if (!it || it.type === 'video') return;
    var dx = e.changedTouches[0].clientX - sx;
    var dy = e.changedTouches[0].clientY - sy;
    if (Math.abs(dx) < 45 || Math.abs(dx) < Math.abs(dy) * 1.4) return;
    stepViewer(dx < 0 ? 1 : -1);
  }, {passive: true});
  document.addEventListener('keydown', function(e){
    if (el('viewer').classList.contains('hidden')) return;
    if (e.key === 'ArrowLeft') stepViewer(-1);
    else if (e.key === 'ArrowRight') stepViewer(1);
    else if (e.key === 'Escape') closeViewer();
  });
})();
el('selMode').onclick = function(){ setSelecting(!selecting); };
el('selCancel').onclick = function(){ setSelecting(false); };
el('selDl').onclick = downloadSelected;
el('selDel').onclick = deleteSelected;
el('fps').onchange = function(){
  startPreview();
  api('/api/v1/settings', {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({previewFps: parseInt(el('fps').value, 10)})});
};

cleanUrl();
if (token) showMain();
</script>
</body>
</html>
"""

    val html: String = HEAD + SCRIPT
}