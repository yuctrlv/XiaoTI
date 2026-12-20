package com.xiaoti.auto.service

import android.content.Context
import android.util.Log
import android.view.Surface
import com.xiaoti.auto.IXiaotiService
import com.xiaoti.auto.virtual.VirtualDisplayHost
import kotlin.system.exitProcess

/**
 * Shizuku UserService（运行在 shell/root 进程内）。
 */
class XiaotiUserService : IXiaotiService.Stub {

    companion object {
        private const val TAG = "XiaoTi-Service"
    }

    private val providedContext: Context?

    constructor(context: Context) : super() {
        providedContext = context
        Log.i(TAG, "UserService 已创建（带 Context），uid=${android.os.Process.myUid()}")
    }

    constructor() : super() {
        providedContext = null
        Log.i(TAG, "UserService 已创建（无参），uid=${android.os.Process.myUid()}")
    }

    private val host: VirtualDisplayHost by lazy {
        VirtualDisplayHost {
            providedContext ?: error("没有 Context，走反射兜底")
        }
    }

    override fun createVirtualDisplay(width: Int, height: Int, densityDpi: Int): Int {
        Log.i(TAG, "收到 createVirtualDisplay($width, $height, $densityDpi)")
        return host.create(width, height, densityDpi, externalSurface = null)
    }

    override fun createVirtualDisplayWithSurface(surface: Surface?, width: Int, height: Int, densityDpi: Int): Int {
        Log.i(TAG, "收到 createVirtualDisplayWithSurface(${width}x$height, dpi=$densityDpi, valid=${surface?.isValid})")
        return host.create(width, height, densityDpi, externalSurface = surface)
    }

    override fun destroyVirtualDisplay() {
        Log.i(TAG, "收到 destroyVirtualDisplay")
        host.destroy()
    }

    override fun destroyVirtualDisplayAndStop(packageName: String?) {
        Log.i(TAG, "收到 destroyVirtualDisplayAndStop(pkg=$packageName)")
        host.destroyAndStop(packageName.orEmpty())
    }

    override fun getDisplayId(): Int = host.liveDisplayId()

    override fun getDisplayInfo(): String = host.describe()

    override fun getDisplayRotation(): Int = host.getDisplayRotation()

    override fun launchApp(component: String, displayId: Int): Boolean {
        Log.i(TAG, "收到 launchApp(component=$component, displayId=$displayId)")
        return host.launchApp(component, displayId)
    }

    override fun grabFrameJpeg(quality: Int): ByteArray = host.grabFrameJpeg(quality)

    override fun grabFrameJpegScaled(quality: Int, scale: Float): ByteArray = host.grabFrameJpegScaled(quality, scale)

    override fun tap(displayId: Int, nx: Float, ny: Float): Boolean = host.tap(displayId, nx, ny)

    override fun tapEx(displayId: Int, nx: Float, ny: Float): String = host.tapEx(displayId, nx, ny)

    override fun launchPackage(packageName: String, displayId: Int): Boolean {
        Log.i(TAG, "收到 launchPackage(packageName=$packageName, displayId=$displayId)")
        return host.launchPackage(packageName, displayId)
    }

    override fun back(displayId: Int): Boolean = host.back(displayId)

    override fun swipe(displayId: Int, nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Int): Boolean =
        host.swipe(displayId, nx1, ny1, nx2, ny2, durationMs)

    override fun grabMainScreenJpeg(quality: Int, scale: Float): ByteArray =
        host.grabMainScreenJpeg(quality, scale)

    override fun getForegroundPackage(): String = host.getForegroundPackage()

    override fun isPackageRunningOnMain(packageName: String?): Boolean =
        host.isPackageRunningOnMain(packageName.orEmpty())

    override fun forceStopPackage(packageName: String?): Boolean =
        host.forceStopPackage(packageName.orEmpty())

    override fun setPackageAudioMuted(packageName: String?, muted: Boolean): Boolean =
        host.setPackageAudioMuted(packageName.orEmpty(), muted)

    override fun attachMainDisplay(): Int {
        Log.i(TAG, "收到 attachMainDisplay（主屏直跑模式）")
        return host.attachMainDisplay()
    }

    override fun tapMainScreenEx(nx: Float, ny: Float): String =
        host.tapMainScreenEx(nx, ny)

    override fun destroy() {
        Log.i(TAG, "收到 destroy，清理并退出 UserService 进程")
        runCatching { host.destroy() }
        exitProcess(0)
    }
}
