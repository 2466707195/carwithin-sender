package com.carwithin.sender.web

/**
 * 内置接收网页：浏览器打开 `http://手机IP:9888` 就能看。
 *
 * 走 MSE（MediaSource），因为 HTTP 页面不是安全上下文，拿不到 WebCodecs。
 * 服务端推的是 fMP4 分片（tag2 初始化段 + tag0/1 分片），这里直接 append。
 */
object ReceiverPage {

    val html: String = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<link rel="icon" href="data:,">
<title>CarWithin 发送端</title>
<style>
html,body{margin:0;height:100%;background:#05070b;color:#fff;overflow:hidden;
  font-family:-apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif}
video{position:absolute;inset:0;width:100%;height:100%;object-fit:contain;background:#000}
#hud{position:fixed;left:12px;bottom:12px;z-index:3;font:11px/1.6 ui-monospace,Menlo,monospace;
  color:#d1d1d6;background:rgba(18,24,36,.72);border-radius:10px;padding:6px 10px;white-space:pre;display:none}
#tip{position:fixed;inset:0;display:flex;align-items:center;justify-content:center;
  text-align:center;padding:0 30px;line-height:1.9;font-size:14px;color:#c9cbd6;z-index:2;pointer-events:none}
#bar{position:fixed;right:12px;bottom:12px;z-index:3;display:flex;gap:8px}
button{background:rgba(18,24,36,.8);color:#fff;border:0;border-radius:11px;padding:8px 12px;
  font:inherit;font-size:12px;cursor:pointer}
</style>
</head>
<body>
<video id="v" autoplay muted playsinline></video>
<div id="tip">正在连接发送端…</div>
<div id="hud"></div>
<div id="bar"><button id="stats">统计</button></div>
<script>
var v = document.getElementById('v');
var tip = document.getElementById('tip');
var hud = document.getElementById('hud');
var queue = [];
var ms = null, sb = null, pendingInit = null, codec = '', lastError = '';
var frames = 0, bytes = 0, lastAt = performance.now(), fps = 0, mbps = 0, latency = 0;
var shown = false;

function setTip(text) { tip.textContent = text; tip.style.display = text ? 'flex' : 'none'; }

function mimeOf() { return 'video/mp4; codecs="' + codec + '"'; }

function connect() {
  var ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/stream');
  ws.binaryType = 'arraybuffer';
  ws.onopen = function () {
    setTip('已连接，等待画面…');
    ws.send(JSON.stringify({
      type: 'ready', decoder: 'mse', audioClock: false,
      viewer: (window.crypto && crypto.randomUUID) ? crypto.randomUUID() : String(Date.now())
    }));
  };
  ws.onclose = function () {
    setTip('连接已断开，3 秒后自动重连…');
    setTimeout(connect, 3000);
  };
  ws.onerror = function () { };
  ws.onmessage = function (event) {
    if (typeof event.data === 'string') {
      var m;
      try { m = JSON.parse(event.data); } catch (e) { return; }
      if (m.type === 'format') { codec = m.codec; startPlayer(); }
      if (m.type === 'status' && !shown) setTip(m.text || '');
      return;
    }
    var u = new Uint8Array(event.data);
    if (u.length < 1) return;
    var tag = u[0], body = u.subarray(1);
    bytes += u.length;
    if (tag === 2) { pendingInit = body; startPlayer(); return; }
    if (tag === 4 || tag === 5) { body = u.subarray(9); }
    if (tag === 0 || tag === 1 || tag === 4 || tag === 5) { frames++; queue.push(body); pump(); }
  };
}

function startPlayer() {
  if (ms || !codec) return;
  if (!window.MediaSource || !MediaSource.isTypeSupported(mimeOf())) {
    setTip('这个浏览器不支持 MSE 播放 ' + codec + '，换 Chrome / Edge 或车机上的新浏览器试试。');
    return;
  }
  ms = new MediaSource();
  v.src = URL.createObjectURL(ms);
  ms.addEventListener('sourceopen', function () {
    try { sb = ms.addSourceBuffer(mimeOf()); } catch (err) {
      setTip('播放器初始化失败：' + err.message);
      return;
    }
    sb.mode = 'sequence';
    sb.addEventListener('updateend', pump);
    if (pendingInit) {
      try { sb.appendBuffer(pendingInit); } catch (e) { }
      pendingInit = null;
    }
    pump();
  });
}

function pump() {
  if (!sb || sb.updating) return;
  try {
    if (sb.buffered.length) {
      var start = sb.buffered.start(0);
      if (v.currentTime - start > 6) {
        sb.remove(start, v.currentTime - 2);
        return;
      }
    }
  } catch (e) { }
  if (!queue.length) return;
  try {
    sb.appendBuffer(queue.shift());
  } catch (err) {
    lastError = err.message || '';
    queue.length = 0;
  }
  if (v.paused) v.play().catch(function () { });
}

v.addEventListener('loadeddata', function () {
  shown = true;
  setTip('');
  v.play().catch(function () { setTip('点一下页面开始播放'); });
});
v.addEventListener('playing', function () {
  shown = true;
  setTip('');
  if (v.buffered.length) latency = Math.max(0, (v.buffered.end(v.buffered.length - 1) - v.currentTime) * 1000);
});

document.getElementById('stats').onclick = function () {
  hud.style.display = hud.style.display === 'block' ? 'none' : 'block';
};

setInterval(function () {
  var now = performance.now();
  var dt = (now - lastAt) / 1000;
  lastAt = now;
  fps = Math.round((frames) / dt);
  mbps = (bytes * 8 / 1000000) / dt;
  frames = 0; bytes = 0;
  try {
    if (v.buffered.length) latency = Math.max(0, (v.buffered.end(v.buffered.length - 1) - v.currentTime) * 1000);
  } catch (e) { }
  if (hud.style.display === 'block') {
    hud.textContent =
      (codec || '-') + '\n' +
      '上屏 ' + fps + ' fps · ' + mbps.toFixed(1) + ' Mbps\n' +
      '缓冲 ' + Math.round(latency) + ' ms' + (lastError ? '\n' + lastError : '');
  }
}, 1000);

connect();
</script>
</body>
</html>
""".trimIndent()
}
