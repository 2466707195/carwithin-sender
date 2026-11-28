package com.carwithin.sender

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.carwithin.sender.capture.ScreenStreamService
import com.carwithin.sender.capture.StreamEngine
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

private object Palette {
    val Brand = Color(0xFF4F46E5)
    val Canvas = Color(0xFFF8F7FC)
    val Ink = Color(0xFF17171F)
    val InkSoft = Color(0xFF5C5C70)
    val Muted = Color(0xFF8A8AA0)
    val Line = Color(0xFFE7E5F0)
    val Success = Color(0xFF11875A)
    val Warning = Color(0xFFB26A00)
}

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private var resolution by mutableStateOf(0)
    private var fps by mutableStateOf(30)
    private var portText by mutableStateOf("9888")
    private var singleApp by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("sender", Context.MODE_PRIVATE)
        resolution = prefs.getInt("resolution", 0)
        fps = prefs.getInt("fps", 30)
        portText = prefs.getString("port", "9888") ?: "9888"
        singleApp = prefs.getBoolean("singleApp", false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Palette.Canvas)) {
                SenderScreen(
                    resolution = resolution,
                    fps = fps,
                    portText = portText,
                    singleApp = singleApp,
                    onSingleApp = {
                        singleApp = it
                        prefs.edit().putBoolean("singleApp", it).apply()
                    },
                    onResolution = {
                        resolution = it
                        prefs.edit().putInt("resolution", it).apply()
                    },
                    onFps = {
                        fps = it
                        prefs.edit().putInt("fps", it).apply()
                    },
                    onPort = {
                        portText = it
                        prefs.edit().putString("port", it).apply()
                    },
                    onStart = { requestCapture() },
                    onStop = {
                        ScreenStreamService.stop(this)
                        StreamEngine.stop()
                    }
                )
            }
        }
    }

    private fun requestCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (singleApp && Build.VERSION.SDK_INT >= 34) {
            // Android 14 起可以在系统弹窗里选「单个应用」，只抓 CarLink 那一块画面。
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
        } else {
            manager.createScreenCaptureIntent()
        }
        captureLauncher.launch(intent)
    }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            ScreenStreamService.start(this, result.resultCode, data, buildConfig())
        } else {
            Toast.makeText(this, "没有拿到录屏授权", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildConfig(): StreamEngine.Config {
        val metrics = resources.displayMetrics
        val (width, height) = when (resolution) {
            1 -> 1920 to 1080
            2 -> evenSize(metrics.widthPixels, metrics.heightPixels)
            else -> 1280 to 720
        }
        val bitrate = when (resolution) {
            1 -> 8_000_000
            2 -> 6_000_000
            else -> 4_000_000
        }
        return StreamEngine.Config(
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate,
            port = portText.toIntOrNull() ?: 9888,
            dpi = metrics.densityDpi
        )
    }

    private fun evenSize(width: Int, height: Int): Pair<Int, Int> {
        val long = maxOf(width, height).coerceAtMost(1920)
        val scale = long.toFloat() / maxOf(width, height)
        val w = ((width * scale).toInt() / 2) * 2
        val h = ((height * scale).toInt() / 2) * 2
        return w.coerceAtLeast(320) to h.coerceAtLeast(240)
    }
}

@Composable
private fun SenderScreen(
    resolution: Int,
    fps: Int,
    portText: String,
    singleApp: Boolean,
    onSingleApp: (Boolean) -> Unit,
    onResolution: (Int) -> Unit,
    onFps: (Int) -> Unit,
    onPort: (String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val state by StreamEngine.state.collectAsStateWithLifecycle()
    val address = "http://${localIpv4() ?: "手机IP"}:${portText}"

    Box(Modifier.fillMaxSize().background(Palette.Canvas)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text("CarWithin 发送端", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Palette.Ink)
                Spacer(Modifier.height(3.dp))
                Text(
                    "把这块屏幕投给浏览器或 CarWithin 接收端 App",
                    fontSize = 12.5.sp,
                    color = Palette.Muted
                )
            }

            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(if (state.running) Palette.Success else Palette.Muted)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (state.running) "正在投送" else "未开始",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = Palette.Ink
                        )
                        Spacer(Modifier.weight(1f))
                        if (state.running) {
                            Text(
                                "观看 ${state.viewers} 台 · ${state.fps} fps · ${state.kbps} kbps",
                                fontSize = 12.sp,
                                color = Palette.InkSoft
                            )
                        }
                    }
                    state.error?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, fontSize = 12.sp, color = Palette.Warning)
                    }
                }

                Card {
                    Text("接收地址", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.Ink)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "同一 Wi-Fi 下，浏览器打开这个地址；也可以在接收端 App 里填这个 IP。",
                        fontSize = 12.sp,
                        color = Palette.Muted,
                        lineHeight = 17.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Palette.Brand.copy(alpha = 0.08f))
                            .padding(horizontal = 14.dp, vertical = 14.dp)
                    ) {
                        Text(
                            address,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = Palette.Brand
                        )
                    }
                    if (state.running && state.width > 0) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "编码 ${state.width}×${state.height} · ${state.codec}",
                            fontSize = 11.sp,
                            color = Palette.Muted
                        )
                    }
                }

                Card {
                    Text("画质", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.Ink)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip("720p", resolution == 0) { onResolution(0) }
                        Chip("1080p", resolution == 1) { onResolution(1) }
                        Chip("跟随屏幕", resolution == 2) { onResolution(2) }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("帧率", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.Ink)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip("30 fps", fps == 30) { onFps(30) }
                        Chip("60 fps", fps == 60) { onFps(60) }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("端口", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.Ink)
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
                            .border(1.dp, Palette.Line, RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        BasicTextField(
                            value = portText,
                            onValueChange = { text ->
                                onPort(text.filter { it.isDigit() }.take(5))
                            },
                            singleLine = true,
                            textStyle = TextStyle(fontSize = 15.sp, color = Palette.Ink),
                            cursorBrush = SolidColor(Palette.Brand),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                Card {
                    Text("采集范围", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.Ink)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "做 CarLink 桥接时，选「只抓单个应用」——系统会让你挑一个 App，只把那个窗口投出去，" +
                            "车机桌面、通知栏和配对码都不会漏出去。需要 Android 14 及以上。",
                        fontSize = 12.sp,
                        color = Palette.Muted,
                        lineHeight = 17.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip("整个屏幕", !singleApp) { onSingleApp(false) }
                        Chip("只抓单个应用", singleApp) { onSingleApp(true) }
                    }
                    if (singleApp && Build.VERSION.SDK_INT < 34) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "当前系统低于 Android 14，只能用整屏采集，这个选项会被忽略。",
                            fontSize = 12.sp,
                            color = Palette.Warning
                        )
                    }
                }

                if (state.running) {
                    BigButton("停止投送", filled = false, onClick = onStop)
                } else {
                    BigButton("开始投送", filled = true, onClick = onStart)
                }

                Card {
                    Text("说明", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.Ink)
                    Spacer(Modifier.height(8.dp))
                    listOf(
                        "系统会弹一次「开始录制或投放」的授权框，必须允许，否则拿不到屏幕内容。",
                        "投送期间通知栏会有一条常驻通知，这是系统要求的前台服务。",
                        "只能看，不能反向操作：Android 的屏幕采集接口没有触控回传通道。",
                        "系统声音默认不随画面传输：Android 10+ 只允许采集「允许被采集」的 App 音频。"
                    ).forEach {
                        Text("· $it", fontSize = 12.sp, color = Palette.InkSoft, lineHeight = 19.sp)
                    }
                }

                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun Card(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Color.White)
            .border(1.dp, Palette.Line.copy(alpha = 0.55f), RoundedCornerShape(20.dp))
            .padding(16.dp),
        content = content
    )
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) Palette.Brand.copy(alpha = 0.12f) else Color.White)
            .border(1.dp, if (selected) Palette.Brand else Palette.Line, RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) Palette.Brand else Palette.Ink
        )
    }
}

@Composable
private fun BigButton(text: String, filled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(50.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (filled) Palette.Brand else Color.White)
            .border(1.dp, if (filled) Palette.Brand else Palette.Line, RoundedCornerShape(16.dp))
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = if (filled) Color.White else Palette.Ink
        )
    }
}

/** 取本机 Wi-Fi 网段的 IPv4，用来拼接收地址。 */
private fun localIpv4(): String? {
    return try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        var fallback: String? = null
        for (nic in Collections.list(interfaces)) {
            if (!nic.isUp || nic.isLoopback) continue
            for (address in Collections.list(nic.inetAddresses)) {
                if (address is Inet4Address && !address.isLoopbackAddress) {
                    val ip = address.hostAddress ?: continue
                    if (nic.name.startsWith("wlan")) return ip
                    if (fallback == null) fallback = ip
                }
            }
        }
        fallback
    } catch (t: Throwable) {
        null
    }
}
