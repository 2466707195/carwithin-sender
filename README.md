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

## 关于 ICCOA CarLink

这套东西**不是** CarLink 车机端，也不会伪装成 CarLink 设备。

原因很直接：ICCOA CarLink 的协议层是给车企的**闭源 SDK**（小米 CarWith / OPPO Car+ / vivo Jovi InCar 走的都是它）。
公开的开源实现 [MiAuto](https://github.com/PiggyBackBayonet/MiAuto) 也印证了这点 —— 它仓库里只有一个纯签名的 stub jar，
真 SDK 的 dex 不进 git，缺了它编出来的 APK「能装但没有任何 CarWith 能力」。

所以这里做的是**不依赖任何闭源 SDK 的那条路**：屏幕采集 → 编码 → 浏览器 / 接收端 App。
如果你拿到了 ICCOA 的 SDK，它给的是一个输出 `Surface`，把这个 Surface 换掉
`StreamEngine` 里 `MediaProjection` 那一层，整条编码 + 推流管线可以直接复用。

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

## 已知边界

- 分辨率在开始投送时固定，中途改要停一次再开。
- 浏览器侧只支持能跑 MSE 的浏览器（Chrome / Edge / 新车机浏览器）；很老的车机浏览器可能不行。
- 投送期间通知栏常驻一条通知，这是 Android 对 `mediaProjection` 前台服务的强制要求。
