package com.carwithin.sender.web

/**
 * 内置接收网页：浏览器打开 `http://手机IP:9888` 就能看。
 *
 * 走 MSE（MediaSource），因为 HTTP 页面不是安全上下文，拿不到 WebCodecs。
 * 页面左上角常驻一行诊断 —— 黑屏时看它就知道卡在哪一步。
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
#tip{position:fixed;inset:0;display:flex;align-items:center;justify-content:center;
  text-align:center;padding:0 40px;line-height:1.9;font-size:14px;color:#c9cbd6;z-index:2;pointer-events:none}
#dbg{position:fixed;left:10px;top:10px;z-index:4;font:11px/1.55 ui-monospace,Menlo,Consolas,monospace;
  color:#9fe1cb;background:rgba(6,20,16,.72);border:1px solid rgba(159,225,203,.25);
  border-radius:8px;padding:6px 9px;white-space:pre}
</style>
</head>
<body>
<video id="v" autoplay muted playsinline></video>
<div id="tip">正在连接发送端…</div>
<div id="dbg">boot</div>
<script>
var v = document.getElementById('v');
var tip = document.getElementById('tip');
var dbg = document.getElementById('dbg');

var codec = '', ms = null, sb = null, pendingInit = null;
var queue = [], waitingKey = true;
var initBytes = 0, frags = 0, appends = 0, dropped = 0, lastError = '', gotFormat = 0;
var frames = 0, bytes = 0, lastAt = performance.now(), fps = 0, mbps = 0;
var shown = false;

function setTip(t) { tip.textContent = t; tip.style.display = t ? 'flex' : 'none'; }
function mimeOf() { return 'video/mp4; codecs="' + codec + '"'; }
function supported() {
  try { return !!(window.MediaSource && MediaSource.isTypeSupported(mimeOf())); } catch (e) { return false; }
}

function refreshDebug() {
  var buf = '-';
  try {
    if (sb && sb.buffered.length) {
      buf = sb.buffered.start(0).toFixed(1) + '~' + sb.buffered.end(sb.buffered.length - 1).toFixed(1);
    }
  } catch (e) { }
  dbg.textContent =
    'codec ' + (codec || '(未收到)') + (gotFormat ? '' : '  <- 等 format') + '\n' +
    'MSE ' + (ms ? ms.readyState : 'null') + (supported() ? ' 支持' : ' 不支持') +
    ' | SB ' + (sb ? (sb.updating ? '写入中' : 'idle') : 'null') + '\n' +
    'init ' + initBytes + 'B | 分片 ' + frags + ' | 已写入 ' + appends + ' | 丢弃 ' + dropped + '\n' +
    'video rs=' + v.readyState + ' paused=' + v.paused + ' t=' + v.currentTime.toFixed(1) + ' buf=' + buf + '\n' +
    (lastError ? 'ERR ' + lastError : 'ERR 无');
}
setInterval(refreshDebug, 500);

function connect() {
  var proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
  var ws = new WebSocket(proto + location.host + '/stream');
  ws.binaryType = 'arraybuffer';
  ws.onopen = function () {
    setTip('已连接，等待画面…');
    ws.send(JSON.stringify({
      type: 'ready', decoder: 'mse', audioClock: false,
      viewer: (window.crypto && crypto.randomUUID) ? crypto.randomUUID() : String(Date.now())
    }));
  };
  ws.onclose = function () {
    setTip('连接已断开，3 秒后重连…');
    ms = null; sb = null; queue = []; waitingKey = true; pendingInit = null;
    setTimeout(connect, 3000);
  };
  ws.onerror = function () { };
  ws.onmessage = function (event) {
    if (typeof event.data === 'string') {
      var m;
      try { m = JSON.parse(event.data); } catch (e) { return; }
      if (m.type === 'format') {
        codec = m.codec; gotFormat = 1;
        setTip('已收到编码信息，等待关键帧…');
        startPlayer();
      } else if (m.type === 'status' && !shown) {
        setTip(m.text || '');
      }
      return;
    }
    var u = new Uint8Array(event.data);
    if (!u.length) return;
    var tag = u[0], body = u.subarray(1);
    bytes += u.length;
    if (tag === 2) { pendingInit = body; initBytes = body.length; startPlayer(); return; }
    if (tag !== 0 && tag !== 1) return;
    frames++;
    if (waitingKey) {
      if (tag !== 1) { dropped++; return; }
      waitingKey = false;
    }
    frags++;
    queue.push(body);
    pump();
  };
}

function startPlayer() {
  if (ms || !codec) return;
  if (!supported()) {
    setTip('这个浏览器不支持 MSE 播放 ' + codec + '（看左上角诊断）');
    return;
  }
  ms = new MediaSource();
  v.src = URL.createObjectURL(ms);
  ms.addEventListener('sourceopen', function () {
    try {
      sb = ms.addSourceBuffer(mimeOf());
    } catch (err) {
      lastError = 'addSourceBuffer: ' + (err && err.name ? err.name : err);
      return;
    }
    try { sb.mode = 'sequence'; } catch (e) { }
    sb.addEventListener('updateend', pump);
    if (pendingInit) {
      try {
        sb.appendBuffer(pendingInit);
        appends++;
      } catch (err) {
        lastError = 'init: ' + (err && err.name ? err.name : err);
      }
      pendingInit = null;
    }
    pump();
  });
}

function pump() {
  if (!sb || sb.updating) return;
  if (ms && ms.readyState !== 'open') return;
  if (!queue.length) return;
  try {
    sb.appendBuffer(queue.shift());
    appends++;
    if (v.paused) v.play().catch(function () { });
  } catch (err) {
    lastError = 'append: ' + (err && err.name ? err.name : err);
    queue.length = 0;
    try {
      if (sb.buffered.length) {
        sb.remove(sb.buffered.start(0), sb.buffered.end(sb.buffered.length - 1));
      }
    } catch (e) { }
  }
}

v.addEventListener('loadeddata', function () {
  shown = true;
  setTip('');
  v.play().catch(function () { setTip('点一下页面开始播放'); });
});
v.addEventListener('playing', function () { shown = true; setTip(''); });
v.addEventListener('error', function () {
  var e = v.error;
  lastError = 'video: ' + (e ? (e.code + '/' + (e.message || '')) : 'unknown');
});

setInterval(function () {
  var now = performance.now(), dt = (now - lastAt) / 1000;
  lastAt = now;
  fps = Math.round(frames / dt);
  mbps = (bytes * 8 / 1000000) / dt;
  frames = 0;
  bytes = 0;
}, 1000);

connect();
</script>
</body>
</html>
""".trimIndent()
}
