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

<section id="login" class="card">
  <div id="loginHint" class="hint">输入相机端屏幕上显示的 6 位配对码。手机需先连上相机热点，或在同一 Wi-Fi。</div>
  <input id="pin" inputmode="numeric" maxlength="6" placeholder="000000" autocomplete="off">
  <div class="row"><button id="doLogin" class="primary">连接相机</button></div>
  <div id="loginErr" class="err"></div>
</section>

<section id="main" class="hidden">
  <div class="live">
    <img id="live" alt="实时预览">
    <div id="recBadge" class="rec hidden">REC 00:00</div>
  </div>
  <div class="row">
    <button id="shoot" class="primary big">拍照</button>
    <button id="recBtn" class="big">开始录像</button>
  </div>
  <div id="stat" class="stat">—</div>
  <div class="row small">
    <label>帧率 <select id="fps"><option>5</option><option selected>10</option><option>15</option><option>20</option></select></label>
    <button id="refresh" class="ghost">刷新</button>
    <button id="logout" class="ghost">退出</button>
  </div>
  <div class="galleryHead"><span>相册</span><span class="tools"><span id="count" class="muted"></span><button id="selMode" class="mini">多选</button></span></div>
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
var token = localStorage.getItem('rcam.token') || '';
var query = new URLSearchParams(location.search);
var urlToken = query.get('t') || '';
var urlPin = query.get('c') || '';
if (urlToken) {
  token = urlToken;
  localStorage.setItem('rcam.token', token);
}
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
  el('login').classList.add('hidden');
  el('main').classList.remove('hidden');
  el('pill').textContent = '已连接';
  el('pill').className = 'pill on';
  startPreview();
  pollStatus();
  statusTimer = setInterval(pollStatus, 2000);
  loadMedia(true);
}
function logout(){
  token = '';
  localStorage.removeItem('rcam.token');
  clearInterval(statusTimer);
  clearInterval(recTimer);
  stopPreview();
  el('live').removeAttribute('src');
  el('main').classList.add('hidden');
  el('login').classList.remove('hidden');
  el('pill').textContent = '未连接';
  el('pill').className = 'pill off';
  el('grid').innerHTML = '';
  el('recBadge').classList.add('hidden');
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
function login(pinOverride, auto){
  var fromUrl = typeof pinOverride === 'string';
  var pin = fromUrl ? pinOverride : el('pin').value.trim();
  if (!fromUrl && !/^[0-9]{6}$/.test(pin)) { el('loginErr').textContent = '请输入 6 位数字配对码'; return; }
  el('doLogin').disabled = true;
  fetch(base + '/api/v1/pair', {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({pin: pin})
  }).then(function(r){
    return r.json().then(function(j){ return {ok: r.ok, j: j}; });
  }).then(function(x){
    el('doLogin').disabled = false;
    if (!x.ok) {
      var code = x.j && x.j.error ? x.j.error.code : '';
      if (auto) {
        el('pin').style.display = '';
        el('doLogin').style.display = '';
        el('loginHint').textContent = '二维码里的配对码已经用过或过期了，重扫一下相机屏幕上最新的网页码。';
        el('loginErr').textContent = '';
        el('pin').focus();
      } else {
        el('loginErr').textContent = code === 'rate_limited' ? '尝试次数过多，等一分钟再试' : '配对码不正确';
      }
      return;
    }
    token = x.j.token;
    localStorage.setItem('rcam.token', token);
    el('pin').value = '';
    el('loginErr').textContent = '';
    cleanUrl();
    showMain();
  }).catch(function(){
    el('doLogin').disabled = false;
    if (auto) {
      el('loginHint').textContent = '连不上相机，确认手机已连上相机热点或同一 Wi-Fi。';
    }
    el('loginErr').textContent = '连不上相机，先确认手机已连上相机热点';
  });
}
function pollStatus(){
  api('/api/v1/status').then(function(r){ return r.json(); }).then(function(s){
    var rec = s.state === 'recording';
    el('recBtn').textContent = rec ? '停止录像' : '开始录像';
    el('recBtn').className = rec ? 'primary big' : 'big';
    el('recBadge').classList.toggle('hidden', !rec);
    if (rec) {
      recStartAt = Date.now() - (s.recordingMs || 0);
      tickRec();
    } else {
      clearInterval(recTimer);
      recTimer = null;
    }
    var parts = [];
    if (s.battery >= 0) parts.push('电量 ' + s.battery + '%');
    if (s.storageFreeBytes) parts.push('剩余 ' + (s.storageFreeBytes / 1073741824).toFixed(1) + ' GB');
    parts.push(rec ? '正在录像' : '待机');
    if (s.lastError) parts.push(s.lastError);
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
  var recording = el('recBtn').textContent === '停止录像';
  var path = recording ? '/api/v1/record/stop' : '/api/v1/record/start';
  api(path, {method: 'POST'}).then(function(r){
    if (!r.ok) throw new Error('fail');
    toast(recording ? '已保存录像' : '开始录像');
    pollStatus();
    if (recording) loadMedia(true);
  }).catch(function(){ toast('操作失败，稍后再试'); });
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
  if (!confirm('删除 ' + currentId + ' ？')) return;
  api('/api/v1/media/' + encodeURIComponent(currentId), {method: 'DELETE'}).then(function(r){
    if (!r.ok) throw new Error('fail');
    toast('已删除');
    closeViewer();
    loadMedia(true);
  }).catch(function(){ toast('删除失败'); });
}

el('doLogin').onclick = login;
el('pin').addEventListener('keydown', function(e){ if (e.key === 'Enter') login(); });
el('shoot').onclick = shoot;
el('recBtn').onclick = toggleRecord;
el('refresh').onclick = function(){ loadMedia(true); };
el('more').onclick = function(){ loadMedia(false); };
el('logout').onclick = logout;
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

if (token) {
  cleanUrl();
  showMain();
} else if (urlPin) {
  // 扫相机屏幕上的网页码：码里带着配对码，直接连，不用手输
  el('pin').style.display = 'none';
  el('doLogin').style.display = 'none';
  el('loginHint').textContent = '正在连接相机…';
  login(urlPin, true);
} else {
  el('pin').focus();
}
</script>
</body>
</html>
"""

    val html: String = HEAD + SCRIPT
}