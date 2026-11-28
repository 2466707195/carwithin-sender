# CarWithin 发送端（Android）

把这块安卓屏幕投出去：**浏览器打开地址就能看**，也可以用我做的 CarWithin 接收端 App（iOS / Android）直接连。

和 CarWithin 的浏览器输出用的是同一套协议，所以接收端不用改一行。

## 它做什么 / 不做什么

| | |
| --- | --- |
| 采集 | `MediaProjection` → `VirtualDisplay` 直接画进编码器的 Surface，不经过 CPU 拷贝 |
| 编码 | `MediaCodec` H.264，支持 720p / 1080p / 跟随屏幕，30 / 60 fps |
| 传输 | 内置 HTTP + WebSocket 服务（默认 9888），一个端口同时提供网页和推流 |
| 浏览器 | 页面走 MSE（fMP4 分片），HTTP 下也能播，不需要装证书 |
| 原生接收端 | 走 webcodecs 通道（AVCC 样本 + avcC），我那两个 App 直接可用 |
| 触控回传 | **不支持**。Android 的屏幕采集接口没有反控通道，只能看不能点 |
| 系统声音 | **默认不传**。Android 10+ 只允许采集「允许被采集」的 App 音频，多数 App 关着 |

## CarLink 桥接模式（两个 App 分工）

目标是：小米 CarWith / OPPO Car+ / vivo Jovi InCar 这些手机连上来，把画面**转换后转发**给浏览器和接收端 App。

碰 CarLink 只有两条路，都很硬：

1. **ICCOA 官方 SDK** —— 只发给车企 / 联盟成员。拿到后它给一个输出 `Surface`，
   把它替换掉 `StreamEngine` 里 `MediaProjection` 那一层，编码 + 推流 + 网页整条管线直接复用。
2. **复用 MiAuto 发行包里注入的 SDK dex** —— 技术上可行，但那是别人的闭源二进制，涉及授权，本项目不这么做。

不碰 SDK 也能达到同样效果，用两个 App 分工：

```
小米 / OPPO / vivo 手机
        │  CarLink（Wi-Fi P2P）
        ▼
MiAuto（车机端，AGPL 开源，发行包自带 SDK dex）
        │  完成握手、解码、渲染到屏幕
        ▼
本 App：只抓 MiAuto 那个窗口 → H.264 → 浏览器 / 接收端 App
```

**关键开关：采集范围 → 只抓单个应用。**
Android 14 起系统弹窗里可以选一个 App，只把那一个窗口投出去，
车机桌面、通知栏、MiAuto 的配对码都不会漏出去。低于 Android 14 只能整屏采集。

部署顺序：

1. 车机上装 MiAuto（[GitHub](https://github.com/PiggyBackBayonet/MiAuto)），手机用系统自带车联去配对
2. 车机上再装本 App，采集范围选「只抓单个应用」，系统弹窗里选 MiAuto
3. 浏览器打开 `http://车机IP:9888`，或接收端 App 填这个 IP

> 注意：CarLink 走 Wi-Fi P2P，模拟器没有真实无线网卡，联调基本跑不通，
> 需要一台有 Wi-Fi 的真车机或 Android 平板。

## 协议

```
GET /            接收网页
GET /stream      WebSocket

← hello / status / format / pong
→ ready {decoder:"webcodecs"|"mse", viewer, audioClock}
→ display {w,h,dpr,hz,h265}
→ ping {t0}
→ keyframe {reason}

二进制帧：1 字节 tag + 数据
  tag=0/1  webcodecs：8 字节大端时间戳(µs) + AVCC 样本（4 字节长度前缀 NAL）
  tag=0/1  mse：fMP4 分片（moof + mdat）
  tag=2    mse：初始化段（ftyp + moov，含 avcC）
```

## 构建

```powershell
# 本地（工具链在 ..\.toolchain，见上一个项目）
powershell -ExecutionPolicy Bypass -File ..\CarWithinAndroid\scripts\build-local.ps1
# 或者直接：
gradle :app:assembleDebug
```

产物 `app/build/outputs/apk/debug/app-debug.apk`，debug 签名，可直接安装。

单元测试（不需要设备，纯 JVM）：

```bash
gradle :app:testDebugUnitTest
```

- `MuxStructureTest` 会把 fMP4 字节流 dump 到 `build/mux-check.mp4`
- `StreamServerTest` 真起一个服务、真做一次 WebSocket 握手（校验 RFC 6455 的 accept 值），
  并逐字节校验 format 与二进制帧

## 用法

1. 装 APK，点「开始投送」，系统弹「开始录制或投放」时点允许。
2. 页面显示 `http://手机IP:9888`。
3. 同一 Wi-Fi 下：浏览器打开这个地址；或在接收端 App 里填这个 IP。
4. 停止投送会同时关掉服务与前台通知。

## 新观众为什么立刻能看到画面

MediaProjection 只在**内容变化**时出帧 —— 屏幕静止时编码器可以好几秒不吐任何数据。
这对新连上的接收端是致命的：它连 init 段都收不到，永远黑屏。

所以服务端缓存了最近一个 GOP（从关键帧起，上限 4MB），新观众一 ready 就把这段重放给他：
MSE 客户端用**新的 muxer** 重封一遍（序号和时间轴从 0 起，它自己的 SourceBuffer 是干净的），
webcodecs 客户端按顺序补样本和时间戳。重放完再接实时流。

页面左上角有常驻诊断框，黑屏时直接读它：
`codec` / MSE 状态 / `init` 字节 / 分片数 / 已写入 / 丢弃 / `video rs=` / `ERR`。

## 已知边界

- 分辨率在开始投送时固定，中途改要停一次再开。
- 浏览器侧只支持能跑 MSE 的浏览器（Chrome / Edge / 新车机浏览器）；很老的车机浏览器可能不行。
- 投送期间通知栏常驻一条通知，这是 Android 对 `mediaProjection` 前台服务的强制要求。
