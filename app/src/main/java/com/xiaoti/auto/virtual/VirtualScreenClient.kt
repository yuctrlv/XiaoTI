package com.xiaoti.auto.virtual

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.xiaoti.auto.BuildConfig
import com.xiaoti.auto.IXiaotiService
import com.xiaoti.auto.service.XiaotiUserService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * App 侧与 UserService 通信的桥（v13 全面升级）：
 *
 * 1. **高帧率直连 Surface（参考 Mika AgentDisplay）**：
 *    在 App 进程直接建 ImageReader，把 Surface 跨 Binder 交给 Shizuku 建虚拟屏。
 *    SurfaceFlinger GPU 直接渲染到 App 内存，零 JPEG 编解码、零 Binder 像素拷贝！
 *    - 小窗展开时：推送最高 ~18 FPS（55ms 间隔）实时扶正预览帧 [livePreviewFrame]；
 *    - 小窗收起时：自动降速到按需取帧，零额外耗电；
 *    - 识图/OCR 拿帧：直接内存取原尺寸扶正图（~5ms），不再卡在 120ms 的 JPEG IPC 上。
 * 2. **横屏自动扶正**：
 *    实时读取虚拟屏旋转角（DisplayManager.getDisplay(id)?.rotation，零 IPC），
 *    遇到横屏应用自动反向旋转扶正，预览和 OpenCV 全程获取正向画面。
 * 3. **冲突检测与彻底清理**：
 *    提供 [isPackageRunningOnMain]、[forceStopPackage]、[destroyDisplayAndStop]。
 */
object VirtualScreenClient {

    private const val TAG = "XiaoTi-Client"
    private const val SERVICE_TAG = "xiaoti-virtual-display"
    private const val SERVICE_VERSION = 20

    private const val PREVIEW_INTERVAL_MS = 55L // ~18 FPS 丝滑预览
    private const val IDLE_INTERVAL_MS = 280L   // 预览关闭时低功耗更新原始帧
    private const val PREVIEW_SHORT_SIDE = 540  // 预览短边上限（清晰且极省内存）

    data class State(
        val connected: Boolean = false,
        val detail: String = "未连接",
        val displayId: Int = -1,
        val displayInfo: String = "未创建",
        val lastLaunchResult: String = "",
        val lastTapResult: String = "",
        val tapCount: Int = 0,
        /** 当前逻辑画面是否横屏（自动根据 rotation 刷新，方便悬浮窗切横屏宽卡） */
        val isLandscapeNow: Boolean = false,
        /** 是否处于主屏直跑模式（Display 0，未创建虚拟副屏） */
        val isMainDisplay: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 实时扶正预览帧流（供悬浮窗和首页直接 collectAsState，零轮询、零 JPEG 解码） */
    private val _livePreviewFrame = MutableStateFlow<Bitmap?>(null)
    val livePreviewFrame: StateFlow<Bitmap?> = _livePreviewFrame.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var service: IXiaotiService? = null

    private val previewObservers = AtomicInteger(0)

    // ---- App 进程内直连 ImageReader 资源 ----
    private val readerLock = Any()
    private var localReader: ImageReader? = null
    private var pumpThread: HandlerThread? = null
    private var pumpHandler: Handler? = null
    private var bufferWidth: Int = 0
    private var bufferHeight: Int = 0
    private var fullFrame: Bitmap? = null
    private var fullFrameRot: Int = Surface.ROTATION_0
    private var scratchBuf: ByteBuffer? = null
    private var hasLocalFrame: Boolean = false
    private var frameSequence = 0L
    private var lastPumpAt: Long = 0L
    @Volatile
    private var pumpScheduled: Boolean = false
    @Volatile
    private var usingLocalSurface: Boolean = false
    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val pumpRunnable = Runnable {
        pumpScheduled = false
        lastPumpAt = SystemClock.uptimeMillis()
        drainLatestFrame()
    }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** 预览界面显示时注册，关闭时注销；有观察者时自动提速到 ~18 FPS，无观察者时自动降频省电 */
    fun setPreviewActive(active: Boolean) {
        val count = if (active) {
            previewObservers.incrementAndGet()
        } else {
            previewObservers.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
        if (count > 0 && usingLocalSurface) {
            schedulePump(immediate = true)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Log.i(TAG, "UserService 已连接 name=$name")
            service = IXiaotiService.Stub.asInterface(binder)
            _state.value = _state.value.copy(connected = true, detail = "UserService 已连接")
            // 冷启动/重连兜底恢复游戏声音，防止极端闪退后残留静音
            if (!com.xiaoti.auto.automation.AutomationRunner.state.value.running) {
                Thread {
                    runCatching { setPackageAudioMuted("com.tencent.tmgp.dfm", false) }
                }.apply { isDaemon = true }.start()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "UserService 已断开 name=$name")
            service = null
            closeLocalReader()
            _state.value = _state.value.copy(connected = false, displayId = -1, isMainDisplay = false, detail = "UserService 已断开")
        }
    }

    fun bind(): Boolean {
        if (service != null) return true
        if (!Shizuku.pingBinder()) {
            _state.value = _state.value.copy(detail = "Shizuku 没连上，无法绑定 UserService")
            return false
        }
        val args = Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, XiaotiUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("vdisplay")
            .debuggable(BuildConfig.DEBUG)
            .version(SERVICE_VERSION)
            .tag(SERVICE_TAG)

        return runCatching {
            Shizuku.bindUserService(args, connection)
            _state.value = _state.value.copy(detail = "正在连接 UserService…")
            Log.i(TAG, "bindUserService 已发起 tag=$SERVICE_TAG version=$SERVICE_VERSION")
            true
        }.onFailure {
            Log.e(TAG, "bindUserService 异常", it)
            _state.value = _state.value.copy(detail = "连接失败：${it.message}")
        }.getOrDefault(false)
    }

    fun unbind() {
        closeLocalReader()
        runCatching {
            val args = Shizuku.UserServiceArgs(
                ComponentName(BuildConfig.APPLICATION_ID, XiaotiUserService::class.java.name),
            ).tag(SERVICE_TAG)
            Shizuku.unbindUserService(args, connection, true)
        }
        service = null
        _state.value = _state.value.copy(connected = false, displayId = -1, detail = "已断开")
    }

    private fun requireService(): IXiaotiService? {
        val s = service
        if (s == null) {
            _state.value = _state.value.copy(detail = "还没连上 UserService")
        }
        return s
    }

    /** 按用户设置准备执行屏幕：主屏直跑直接挂载 Display 0，否则创建虚拟副屏 */
    fun prepareForRun(context: Context): Int {
        val settings = com.xiaoti.auto.settings.AppSettings.load(context)
        if (settings.isMainDisplayMode) return attachMainDisplay()
        val cfg = VirtualDisplayConfig.load(context)
        return createDisplay(cfg.width, cfg.height, cfg.densityDpi)
    }

    /** 挂载主屏直跑模式（Display 0），用于虚拟副屏不兼容的机型 */
    fun attachMainDisplay(): Int {
        val s = requireService() ?: return -1
        closeLocalReader()
        return runCatching {
            val id = s.attachMainDisplay()
            val info = runCatching { s.getDisplayInfo() }.getOrDefault("主屏直跑")
            _state.value = _state.value.copy(
                displayId = id,
                displayInfo = info,
                isLandscapeNow = false,
                isMainDisplay = id == 0,
                detail = if (id >= 0) "主屏模式已就绪" else "主屏模式启动失败",
            )
            Log.i(TAG, "attachMainDisplay 完成 id=$id info=$info")
            id
        }.onFailure {
            Log.e(TAG, "attachMainDisplay 异常", it)
            _state.value = _state.value.copy(isMainDisplay = false, detail = "主屏模式启动异常：${it.message}")
        }.getOrDefault(-1)
    }

    /** 建虚拟屏：优先走本进程 Surface 高帧率直连，不支持时自动降级到远端 Reader */
    fun createDisplay(width: Int, height: Int, densityDpi: Int): Int {
        val s = requireService() ?: return -1
        closeLocalReader()

        return runCatching {
            val thread = HandlerThread("dfm-display-pump").apply { start() }
            val handler = Handler(thread.looper)
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)

            var id = -1
            val directOk = runCatching {
                id = s.createVirtualDisplayWithSurface(reader.surface, width, height, densityDpi)
                id >= 0
            }.onFailure {
                Log.w(TAG, "直连 Surface 建屏失败，回退远端 Reader 模式：${it.message}")
            }.getOrDefault(false)

            if (directOk) {
                synchronized(readerLock) {
                    localReader = reader
                    pumpThread = thread
                    pumpHandler = handler
                    bufferWidth = width
                    bufferHeight = height
                    hasLocalFrame = false
                    usingLocalSurface = true
                }
                reader.setOnImageAvailableListener({ schedulePump(immediate = false) }, handler)
                schedulePump(immediate = true)
            } else {
                runCatching { reader.close() }
                runCatching { thread.quitSafely() }
                usingLocalSurface = false
                id = s.createVirtualDisplay(width, height, densityDpi)
            }

            val info = runCatching { s.getDisplayInfo() }.getOrDefault("")
            val rot = queryRotation(id)
            val land = isLandscapeFor(width, height, rot)
            _state.value = _state.value.copy(
                displayId = id,
                displayInfo = info,
                isLandscapeNow = land,
                isMainDisplay = false,
                detail = if (id >= 0) "虚拟屏已创建" else "虚拟屏创建失败",
            )
            Log.i(TAG, "createDisplay 完成 id=$id direct=$directOk info=$info")
            id
        }.onFailure {
            Log.e(TAG, "createDisplay 异常", it)
            closeLocalReader()
            _state.value = _state.value.copy(detail = "创建虚拟屏异常：${it.message}")
        }.getOrDefault(-1)
    }

    fun destroyDisplay() {
        closeLocalReader()
        val s = service ?: return
        runCatching { s.destroyVirtualDisplay() }
            .onFailure { Log.w(TAG, "destroyVirtualDisplay 失败", it) }
        _state.value = _state.value.copy(
            displayId = -1,
            displayInfo = "未创建",
            isLandscapeNow = false,
            isMainDisplay = false,
            detail = "虚拟屏已销毁",
        )
    }

    /** 销毁副屏并彻底关闭副屏上的目标应用（removeTask + am force-stop），防止弹回前台或后台残留 */
    fun destroyDisplayAndStop(packageName: String) {
        val wasMain = _state.value.isMainDisplay
        closeLocalReader()
        val s = service ?: return
        runCatching { s.destroyVirtualDisplayAndStop(packageName) }
            .onFailure {
                Log.w(TAG, "destroyVirtualDisplayAndStop 失败，退回普通销毁：${it.message}")
                runCatching { s.destroyVirtualDisplay() }
            }
        _state.value = _state.value.copy(
            displayId = -1,
            displayInfo = "未创建",
            isLandscapeNow = false,
            isMainDisplay = false,
            detail = if (wasMain) "主屏任务与游戏已关闭" else "副屏与应用已彻底关闭",
        )
    }

    /** 启动前检查目标 App 是否正在手机主屏运行 */
    fun isPackageRunningOnMain(packageName: String): Boolean {
        val s = service ?: return false
        return runCatching { s.isPackageRunningOnMain(packageName) }.getOrDefault(false)
    }

    /** 强行关闭目标应用（用于冲突冷启动） */
    fun forceStopPackage(packageName: String): Boolean {
        val s = service ?: return false
        return runCatching { s.forceStopPackage(packageName) }.getOrDefault(false)
    }

    /** 仅对目标应用包名静音/恢复声音（走 appops，绝不影响主屏刷视频或听歌） */
    fun setPackageAudioMuted(packageName: String, muted: Boolean): Boolean {
        val s = service ?: return false
        return runCatching { s.setPackageAudioMuted(packageName, muted) }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- 高帧率直连取帧与自动扶正

    private fun schedulePump(immediate: Boolean) {
        val h = pumpHandler ?: return
        if (pumpScheduled && !immediate) return
        pumpScheduled = true
        val interval = if (previewObservers.get() > 0) PREVIEW_INTERVAL_MS else IDLE_INTERVAL_MS
        val wait = if (immediate) 0L else (lastPumpAt + interval - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        if (wait == 0L) h.post(pumpRunnable) else h.postDelayed(pumpRunnable, wait)
    }

    private fun drainLatestFrame() {
        val reader = synchronized(readerLock) { localReader } ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride != 4 || rowStride < image.width * 4) return

            val strideW = rowStride / pixelStride
            val imgH = image.height
            val dispId = _state.value.displayId
            val rot = queryRotation(dispId)

            var previewBmp: Bitmap? = null
            var curLandscape = false

            synchronized(readerLock) {
                if (localReader !== reader) return
                var bmp = fullFrame
                if (bmp == null || bmp.isRecycled || bmp.width != strideW || bmp.height != imgH) {
                    bmp?.let { if (!it.isRecycled) it.recycle() }
                    bmp = Bitmap.createBitmap(strideW, imgH, Bitmap.Config.ARGB_8888)
                    fullFrame = bmp
                }
                val buf = plane.buffer
                buf.rewind()
                val needBytes = strideW * imgH * 4
                if (buf.remaining() >= needBytes) {
                    bmp.copyPixelsFromBuffer(buf)
                } else {
                    var scratch = scratchBuf
                    if (scratch == null || scratch.capacity() < needBytes) {
                        scratch = ByteBuffer.allocateDirect(needBytes)
                        scratchBuf = scratch
                    }
                    scratch.clear()
                    scratch.put(buf)
                    scratch.rewind()
                    bmp.copyPixelsFromBuffer(scratch)
                }
                fullFrameRot = rot
                frameSequence++
                hasLocalFrame = true
                curLandscape = isLandscapeFor(bufferWidth, bufferHeight, rot)

                if (previewObservers.get() > 0) {
                    previewBmp = renderUpright(
                        src = bmp,
                        bufW = bufferWidth,
                        bufH = bufferHeight,
                        rotation = rot,
                        maxShortSide = PREVIEW_SHORT_SIDE,
                    )
                }
            }

            if (_state.value.isLandscapeNow != curLandscape) {
                _state.value = _state.value.copy(isLandscapeNow = curLandscape)
            }
            if (previewBmp != null) {
                _livePreviewFrame.value = previewBmp
            }
        } catch (t: Throwable) {
            Log.w(TAG, "本地帧提取异常：${t.message}")
        } finally {
            runCatching { image.close() }
        }
    }

    /** 零 IPC 直接从本进程拿原尺寸扶正 Bitmap（调用方用完负责 recycle） */
    fun grabLatestBitmap(): Bitmap? = grabNumberedFrame()?.second

    fun grabNumberedFrame(): Pair<Long, Bitmap>? {
        if (usingLocalSurface) {
            // 尽量顺手拉一下最新帧，确保画面不滞后
            drainLatestFrame()
            return synchronized(readerLock) {
                val bmp = fullFrame
                if (!hasLocalFrame || bmp == null || bmp.isRecycled) {
                    null
                } else {
                    frameSequence to renderUpright(bmp, bufferWidth, bufferHeight, fullFrameRot, maxShortSide = 0)
                }
            }
        }
        if (_state.value.isMainDisplay) {
            val jpeg = grabMainScreenJpeg(quality = 88, scale = 1.0f) ?: return null
            val bmp = runCatching { android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
                ?: return null
            val seq = synchronized(readerLock) { ++frameSequence }
            val land = bmp.width > bmp.height
            if (_state.value.isLandscapeNow != land) {
                _state.value = _state.value.copy(isLandscapeNow = land)
            }
            return seq to bmp
        }
        return null
    }

    private fun queryRotation(displayId: Int): Int {
        if (displayId < 0) return Surface.ROTATION_0
        val dm = appContext?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val localRot = runCatching { dm?.getDisplay(displayId)?.rotation }.getOrNull()
        if (localRot != null) return localRot
        return runCatching { service?.getDisplayRotation() }.getOrNull() ?: Surface.ROTATION_0
    }

    private fun isLandscapeFor(bufW: Int, bufH: Int, rot: Int): Boolean {
        val sideways = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
        val lw = if (sideways) bufH else bufW
        val lh = if (sideways) bufW else bufH
        return lw > lh
    }

    /**
     * 按虚拟屏当前 rotation 将物理缓冲扶正为正向画面（参考 Mika DisplayFrame.kt）。
     * maxShortSide > 0 时同时按短边缩放到预览尺寸，一步到位无多余中间图。
     */
    private fun renderUpright(
        src: Bitmap,
        bufW: Int,
        bufH: Int,
        rotation: Int,
        maxShortSide: Int,
    ): Bitmap {
        val sideways = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        val logW = (if (sideways) bufH else bufW).coerceAtLeast(1)
        val logH = (if (sideways) bufW else bufH).coerceAtLeast(1)

        val scale = if (maxShortSide > 0) {
            val shortSide = minOf(logW, logH)
            if (shortSide > maxShortSide) maxShortSide.toFloat() / shortSide else 1f
        } else {
            1f
        }
        val outW = (logW * scale).toInt().coerceAtLeast(1)
        val outH = (logH * scale).toInt().coerceAtLeast(1)

        val dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(dst)
        canvas.scale(outW.toFloat() / logW, outH.toFloat() / logH)
        when (rotation) {
            Surface.ROTATION_90 -> {
                canvas.translate(0f, bufW.toFloat())
                canvas.rotate(-90f)
            }
            Surface.ROTATION_180 -> {
                canvas.translate(bufW.toFloat(), bufH.toFloat())
                canvas.rotate(180f)
            }
            Surface.ROTATION_270 -> {
                canvas.translate(bufH.toFloat(), 0f)
                canvas.rotate(90f)
            }
        }
        val content = Rect(0, 0, bufW.coerceAtMost(src.width), bufH.coerceAtMost(src.height))
        canvas.drawBitmap(src, content, content, drawPaint)
        return dst
    }

    private fun closeLocalReader() {
        val threadToQuit: HandlerThread?
        synchronized(readerLock) {
            usingLocalSurface = false
            pumpScheduled = false
            pumpHandler?.removeCallbacks(pumpRunnable)
            runCatching { localReader?.setOnImageAvailableListener(null, null) }
            runCatching { localReader?.close() }
            localReader = null
            fullFrame?.let { if (!it.isRecycled) it.recycle() }
            fullFrame = null
            scratchBuf = null
            hasLocalFrame = false
            threadToQuit = pumpThread
            pumpThread = null
            pumpHandler = null
        }
        runCatching { threadToQuit?.quitSafely() }
        _livePreviewFrame.value = null
    }

    // ---------------------------------------------------------------- 应用启动、抓帧与触控

    fun launch(component: String, displayId: Int): Boolean {
        val s = requireService() ?: return false
        return runCatching {
            val ok = s.launchApp(component, displayId)
            _state.value = _state.value.copy(
                lastLaunchResult = if (ok) "✅ 已启动 $component → display $displayId" else "❌ 启动失败 $component",
            )
            ok
        }.onFailure {
            Log.e(TAG, "launchApp 异常", it)
        }.getOrDefault(false)
    }

    fun launchPackage(packageName: String): Boolean {
        val s = requireService() ?: return false
        val displayId = _state.value.displayId
        return runCatching {
            val ok = s.launchPackage(packageName, displayId)
            _state.value = _state.value.copy(
                lastLaunchResult = if (ok) "✅ 已启动 $packageName → display $displayId" else "❌ 启动失败 $packageName",
            )
            ok
        }.onFailure {
            Log.e(TAG, "launchPackage 异常", it)
        }.getOrDefault(false)
    }

    fun back(): Boolean {
        val s = requireService() ?: return false
        return runCatching { s.back(_state.value.displayId) }.getOrDefault(false)
    }

    fun swipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Int = 380): Boolean {
        val s = requireService() ?: return false
        return runCatching { s.swipe(_state.value.displayId, nx1, ny1, nx2, ny2, durationMs) }.getOrDefault(false)
    }

    fun grabPreviewJpeg(quality: Int = 55): ByteArray? {
        if (usingLocalSurface) {
            val bmp = grabLatestBitmap() ?: return null
            return try {
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 95), out)
                out.toByteArray()
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
        val s = service ?: return null
        return runCatching { s.grabFrameJpeg(quality) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun grabFrameForOcr(quality: Int = 90): ByteArray? {
        if (usingLocalSurface) {
            val bmp = grabLatestBitmap() ?: return null
            return try {
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 100), out)
                out.toByteArray()
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
        val s = service ?: return null
        return runCatching { s.grabFrameJpegScaled(quality, 1.0f) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun grabMainScreenJpeg(quality: Int = 90, scale: Float = 1.0f): ByteArray? {
        val s = service ?: return null
        return runCatching { s.grabMainScreenJpeg(quality, scale) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun getForegroundPackage(): String {
        val s = service ?: return ""
        return runCatching { s.getForegroundPackage().orEmpty() }.getOrDefault("")
    }

    fun tap(nx: Float, ny: Float): Boolean = tapEx(nx, ny).startsWith("OK")

    /** 保持虚拟副屏不动，临时向主屏（Display 0）注入一次点击（用于 HyperOS 跨屏 QQ 授权接力） */
    fun tapMainScreen(nx: Float, ny: Float): Boolean {
        val s = requireService() ?: return false
        val res = runCatching { s.tapMainScreenEx(nx, ny) }.getOrDefault("FAIL")
        return res.startsWith("OK")
    }

    fun tapEx(nx: Float, ny: Float): String {
        val pct = "${"%.1f".format(nx * 100)}%, ${"%.1f".format(ny * 100)}%"
        val s = requireService() ?: return "FAIL: 还没连上 UserService"
        val displayId = _state.value.displayId
        if (displayId < 0) return "FAIL: 还没准备运行画面"

        val result = runCatching { s.tapEx(displayId, nx, ny) }
            .getOrElse { "FAIL: 调用服务端异常：${it.message}" }
        val ok = result.startsWith("OK")
        val targetLabel = if (_state.value.isMainDisplay) "主屏" else "副屏"

        _state.value = _state.value.copy(
            lastTapResult = if (ok) "✅ 已点$targetLabel $pct（display $displayId）" else "❌ 点击失败 $pct → $result",
            tapCount = if (ok) _state.value.tapCount + 1 else _state.value.tapCount,
        )
        return result
    }
}
