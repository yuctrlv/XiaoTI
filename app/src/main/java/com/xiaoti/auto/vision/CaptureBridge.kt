package com.xiaoti.auto.vision

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.xiaoti.auto.rules.RunTargetStore
import com.xiaoti.auto.ui.CaptureCropActivity
import com.xiaoti.auto.ui.OverlayPanel
import com.xiaoti.auto.virtual.VirtualScreenClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * 截屏框选工具与主界面 / 实验室 / 规则页之间的轻量内存桥。
 *
 * 为什么用内存桥而不是 Intent.putExtra 传 Bitmap：
 * Android Intent 的 Binder 事务上限约 1MB，整屏截图很容易直接抛 TransactionTooLargeException；
 * 放这里只在同一进程内传递引用，安全、零拷贝、退出即回收。
 */
object CaptureBridge {

    data class PendingCapture(
        val bitmap: Bitmap,
        val sourceLabel: String,
        val displayId: Int?,
        val foregroundPkg: String,
        val twoStage: Boolean = true,
    )

    @Volatile
    private var pending: PendingCapture? = null

    /** 框选页新增了规则步骤后递增，通知 MainActivity 立即刷新 App 列表 */
    private val _appsVersion = MutableStateFlow(0)
    val appsVersion: StateFlow<Int> = _appsVersion.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())

    fun takePendingCapture(): PendingCapture? = pending

    fun clearPendingCapture(recycle: Boolean = false) {
        val old = pending
        pending = null
        if (recycle) {
            old?.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun notifyAppsChanged() {
        _appsVersion.value = _appsVersion.value + 1
    }

    /**
     * 一键抓屏并唤起全屏 PC 风格框选裁剪器：
     * - useMainScreen = true：先暂时隐身悬浮窗（参考 Mika 做法，避免把悬浮球截进画面），
     *   再通过 Shizuku 截取当前手机主屏（任意正常打开的软件都能直接截！）。
     * - useMainScreen = false：直接从虚拟副屏 ImageReader 抓一帧清晰原图。
     */
    suspend fun captureAndOpenCropper(
        context: Context,
        useMainScreen: Boolean,
        twoStage: Boolean = true,
    ): Boolean {
        val appCtx = context.applicationContext
        // 先确保 Shizuku UserService 已连上
        if (!VirtualScreenClient.state.value.connected) {
            withContext(Dispatchers.Main) { VirtualScreenClient.bind() }
            var waited = 0
            while (!VirtualScreenClient.state.value.connected && waited < 10) {
                delay(150)
                waited++
            }
        }
        if (!VirtualScreenClient.state.value.connected) {
            toast(appCtx, "还没连上 Shizuku 服务，先去小替设置里授权一下哦～")
            return false
        }

        if (useMainScreen) {
            withContext(Dispatchers.Main) { OverlayPanel.setTemporarilyHidden(true) }
            // 等 320ms 确保系统合成器把悬浮球彻底从主屏帧缓冲移除，再执行 screencap
            delay(320)
        }

        val captured = withContext(Dispatchers.IO) {
            if (useMainScreen) {
                val fgPkg = VirtualScreenClient.getForegroundPackage().ifBlank { RunTargetStore.load(appCtx) }
                val bytes = VirtualScreenClient.grabMainScreenJpeg(quality = 92, scale = 1.0f)
                val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                if (bmp != null) {
                    PendingCapture(
                        bitmap = bmp,
                        sourceLabel = "手机主屏",
                        displayId = 0,
                        foregroundPkg = fgPkg,
                        twoStage = twoStage,
                    )
                } else {
                    null
                }
            } else {
                val state = VirtualScreenClient.state.value
                val direct = VirtualScreenClient.grabLatestBitmap()
                val bmp = direct ?: VirtualScreenClient.grabFrameForOcr(92)?.let {
                    BitmapFactory.decodeByteArray(it, 0, it.size)
                }
                if (bmp != null) {
                    PendingCapture(
                        bitmap = bmp,
                        sourceLabel = "副屏 #${state.displayId}",
                        displayId = state.displayId.takeIf { it >= 0 },
                        foregroundPkg = RunTargetStore.load(appCtx),
                        twoStage = twoStage,
                    )
                } else {
                    null
                }
            }
        }

        if (captured == null) {
            withContext(Dispatchers.Main) { OverlayPanel.setTemporarilyHidden(false) }
            toast(
                appCtx,
                if (useMainScreen) "截取主屏失败，请确认 Shizuku 正常运行"
                else "副屏还没画面，请先在副屏打开目标应用",
            )
            return false
        }

        clearPendingCapture(recycle = true)
        pending = captured

        withContext(Dispatchers.Main) {
            val intent = Intent(appCtx, CaptureCropActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            appCtx.startActivity(intent)
        }
        return true
    }

    private fun toast(context: Context, text: String) {
        mainHandler.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
    }
}
