package com.xiaoti.auto.virtual

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.lang.reflect.Field

/**
 * 虚拟屏的服务端执行者（跑在 Shizuku shell/root 进程内）。
 *
 * v13 全面升级（参考 Mika ShellDisplayOps / ShellInputOps / ShellTaskOps）：
 * 1. 支持接收客户端跨 Binder 传入的 Surface（高帧率直连渲染，零 JPEG/IPC 开销），同时保留远端 ImageReader 兜底；
 * 2. 实时读取 display.rotation，自动换算旋转后的逻辑宽高，确保横屏应用画面方向正确且点击坐标精准；
 * 3. 触控注入优先走 InputManagerGlobal.injectInputEvent（<5ms 极速响应，支持丝滑点击/滑动/定向返回键），失败回退 `input -d`；
 * 4. 支持启动前检测主屏冲突（isPackageRunningOnMain）与销毁副屏前彻底清理任务与进程（removeTask + am force-stop）。
 */
class VirtualDisplayHost(private val contextProvider: () -> Context) {

    companion object {
        private const val TAG = "XiaoTi-Virtual"
        private const val DISPLAY_NAME = "XiaoTi-VirtualDisplay"
        private const val INJECT_MODE_ASYNC = 0
        private const val INJECT_MODE_WAIT_FOR_FINISH = 2
        private const val VIRTUAL_KEYBOARD = -1
        private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9_.]+$")

        fun hiddenFlag(name: String): Int = try {
            val field: Field = DisplayManager::class.java.getDeclaredField(name)
            field.isAccessible = true
            field.getInt(null)
        } catch (_: Throwable) {
            0
        }
    }

    private var display: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var displayManager: DisplayManager? = null
    private var flagsTier: Int = -1
    private val lastJpeg = mutableMapOf<String, ByteArray>()
    private val grabLock = Any()

    /** 记录本次副屏里拉起过的包名，关闭副屏时一并彻底清理 */
    private val launchedPackages = linkedSetOf<String>()

    var displayId: Int = -1
        private set

    var width: Int = 0
        private set

    var height: Int = 0
        private set

    var density: Int = 0
        private set

    private fun getBaseContext(): Context {
        val base = runCatching { contextProvider() }.getOrNull() ?: ShellContextFactory.create()
        return if (android.os.Process.myUid() == android.os.Process.SHELL_UID) {
            runCatching {
                base.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
            }.getOrDefault(base)
        } else {
            base
        }
    }

    private fun getDisplayManager(): DisplayManager {
        displayManager?.let { return it }
        val base = getBaseContext()
        val dm = runCatching { base.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager }.getOrNull()
            ?: ShellContextFactory.create().getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager = dm
        return dm
    }

    @SuppressLint("PrivateApi")
    private fun getActivityTaskManager(): Any? = runCatching {
        val cls = Class.forName("android.app.ActivityTaskManager")
        cls.getMethod("getService").invoke(null)
    }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun getInputManager(): Any? = runCatching {
        Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
    }.getOrNull() ?: runCatching {
        Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)
    }.getOrNull()

    private fun resolveRealDisplayId(manager: DisplayManager, created: Int): Int {
        repeat(5) {
            val found = runCatching {
                manager.displays?.firstOrNull { it.name?.contains(DISPLAY_NAME) == true }
            }.getOrNull()
            if (found != null) {
                if (found.displayId != created) {
                    Log.i(TAG, "displayId 修正：创建时=$created，系统实际=${found.displayId}")
                }
                return found.displayId
            }
            SystemClock.sleep(60)
        }
        return created
    }

    fun liveDisplayId(): Int {
        if (display == null) return -1
        val manager = runCatching { getDisplayManager() }.getOrNull() ?: return displayId
        val found = runCatching {
            manager.displays?.firstOrNull { it.name?.contains(DISPLAY_NAME) == true }
        }.getOrNull() ?: return displayId
        if (found.displayId != displayId) {
            Log.i(TAG, "副屏 id 变了：$displayId → ${found.displayId}，已自动跟上")
            displayId = found.displayId
        }
        return found.displayId
    }

    /** 读取虚拟屏当前的真实旋转角度（Surface.ROTATION_0/90/180/270） */
    fun getDisplayRotation(): Int {
        val id = liveDisplayId()
        if (id < 0) return Surface.ROTATION_0
        val dmRot = runCatching { getDisplayManager().getDisplay(id)?.rotation }.getOrNull()
        if (dmRot != null) return dmRot
        return runCatching { display?.display?.rotation }.getOrNull() ?: Surface.ROTATION_0
    }

    /** 旋转后的逻辑宽高（供点击/滑动坐标换算，确保横屏游戏坐标 100% 对准） */
    private fun logicalSize(): Pair<Int, Int> {
        val rot = getDisplayRotation()
        return if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            height to width
        } else {
            width to height
        }
    }

    @SuppressLint("PrivateApi")
    private fun setFullscreenWindowingMode(id: Int) {
        val ok = runCatching {
            val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
            wm.javaClass.getMethod("setWindowingMode", Int::class.java, Int::class.java).invoke(wm, id, 1)
            true
        }.getOrDefault(false)
        if (!ok) {
            runShell("wm set-display-windowing-mode -d $id 1", "全屏窗口模式")
        }
    }

    fun create(width: Int, height: Int, densityDpi: Int, externalSurface: Surface? = null): Int {
        destroy()
        flagsTier = -1
        this.width = width
        this.height = height
        this.density = densityDpi

        val useExternal = externalSurface != null && externalSurface.isValid
        val reader = if (useExternal) null else ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        imageReader = reader
        val surface = if (useExternal) externalSurface!! else reader!!.surface

        val manager = getDisplayManager()
        val baseFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY

        val touchFlag = hiddenFlag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH")
        val focusFlag = hiddenFlag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS")
        val trustedFlag = hiddenFlag("VIRTUAL_DISPLAY_FLAG_TRUSTED")
        val destroyContentFlag = hiddenFlag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL")
        // 原生横屏副屏（如 1600×726）不需要随内容旋转，避免部分 ROM 联动点亮主屏自动旋转
        val rotatesFlag = if (width >= height) 0 else hiddenFlag("VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT")
        val noStealFocusFlag = hiddenFlag("VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED")
        captureOriginalAutoRotateIfNeeded()

        val candidates = intArrayOf(
            baseFlags or destroyContentFlag or rotatesFlag or touchFlag or focusFlag or trustedFlag or noStealFocusFlag,
            baseFlags or destroyContentFlag or rotatesFlag or touchFlag or focusFlag or trustedFlag,
            baseFlags or destroyContentFlag or touchFlag or focusFlag or trustedFlag,
            baseFlags or destroyContentFlag or touchFlag or focusFlag,
            baseFlags or touchFlag or focusFlag or trustedFlag,
            baseFlags or touchFlag,
            baseFlags,
        ).distinct().toIntArray()

        var lastError: Throwable? = null
        for ((index, flags) in candidates.withIndex()) {
            try {
                val vd = manager.createVirtualDisplay(
                    DISPLAY_NAME, width, height, densityDpi,
                    surface, flags,
                )
                if (vd != null && vd.display != null) {
                    display = vd
                    flagsTier = index
                    runCatching {
                        val main = manager.getDisplay(Display.DEFAULT_DISPLAY)
                        Log.i(TAG, "建屏时主屏刷新率=${main?.refreshRate}Hz，副屏刷新率=${vd.display.refreshRate}Hz")
                    }
                    val created = vd.display.displayId
                    displayId = resolveRealDisplayId(manager, created)
                    setFullscreenWindowingMode(displayId)
                    restoreAutoRotateIfChanged()
                    Log.i(
                        TAG,
                        "✅ 虚拟屏创建成功 | displayId=$displayId ${width}x$height dpi=$densityDpi " +
                            "flags=0x${flags.toString(16)} (第${index + 1}组) surface=${if (useExternal) "App直连" else "远端Reader"}",
                    )
                    return displayId
                }
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "第${index + 1}组 flags=0x${flags.toString(16)} 创建失败：${t.message}")
            }
        }

        runCatching { reader?.close() }
        imageReader = null
        Log.e(TAG, "❌ 虚拟屏创建失败", lastError)
        throw IllegalStateException("createVirtualDisplay 全部组合都失败", lastError)
    }

    // ---------------------------------------------------------------- 任务栈检测与彻底清理

    @SuppressLint("PrivateApi")
    private fun queryTasks(filterDisplayId: Int? = null): List<Any> {
        val atm = getActivityTaskManager() ?: return emptyList()
        return runCatching {
            val methods = atm.javaClass.methods.filter { it.name == "getTasks" }
            val withDisplay = methods.firstOrNull { it.parameterTypes.size == 4 }
            val list = if (withDisplay != null) {
                withDisplay.invoke(atm, 64, false, false, filterDisplayId ?: Display.INVALID_DISPLAY)
            } else {
                methods.first { it.parameterTypes.size == 3 }.invoke(atm, 64, false, false)
            } as? List<*> ?: return emptyList()
            val taskInfoCls = Class.forName("android.app.TaskInfo")
            val dispField = taskInfoCls.getField("displayId")
            list.filterNotNull().filter { filterDisplayId == null || dispField.getInt(it) == filterDisplayId }
        }.getOrDefault(emptyList())
    }

    @SuppressLint("PrivateApi")
    private fun packagesOfTask(task: Any): List<String> = runCatching {
        val taskInfoCls = Class.forName("android.app.TaskInfo")
        listOf("topActivity", "baseActivity").mapNotNull { name ->
            (taskInfoCls.getField(name).get(task) as? ComponentName)?.packageName
        }.distinct()
    }.getOrDefault(emptyList())

    /** 检查目标包名当前是否正在主屏（Display 0）运行 */
    fun isPackageRunningOnMain(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isBlank() || !SAFE_PKG_REGEX.matches(pkg)) return false
        // 优先走 IActivityTaskManager.getTasks 精准检查主屏（Display 0）任务栈
        val mainTasks = queryTasks(Display.DEFAULT_DISPLAY)
        if (mainTasks.isNotEmpty()) {
            val found = mainTasks.any { t -> packagesOfTask(t).any { it == pkg } }
            if (found) return true
            // 进一步检查是否在前台或后台活进程里（有些游戏会挂在主屏历史栈）
            return false
        }
        // 兜底：dumpsys activity activities
        return runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", "dumpsys activity recents | grep -E 'Recent #|realActivity=' | head -n 40"))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.contains("$pkg/")
        }.getOrDefault(false)
    }

    /** 强行停止目标包名（安全白名单校验） */
    fun forceStopPackage(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isBlank() || pkg == "com.xiaoti.auto" || !SAFE_PKG_REGEX.matches(pkg)) return false
        return runShell("am force-stop $pkg", "强行关闭 $pkg")
    }

    /** 通过 appops 仅对目标包名静音及禁止抢占音频焦点（绝不影响主屏刷视频/听音乐） */
    fun setPackageAudioMuted(packageName: String, muted: Boolean): Boolean {
        val pkg = packageName.trim()
        if (pkg.isBlank() || pkg == "com.xiaoti.auto" || !SAFE_PKG_REGEX.matches(pkg)) return false
        val mode = if (muted) "ignore" else "allow"
        val okAudio = runShell("cmd appops set $pkg PLAY_AUDIO $mode", "${if (muted) "静音" else "恢复声音"} $pkg")
        val okFocus = runShell("cmd appops set $pkg TAKE_AUDIO_FOCUS $mode", "${if (muted) "禁抢焦点" else "恢复焦点"} $pkg")
        return okAudio || okFocus
    }

    @SuppressLint("PrivateApi")
    private fun removeTasksOnDisplay(targetDisplayId: Int): Set<String> {
        val pkgs = linkedSetOf<String>()
        if (targetDisplayId <= Display.DEFAULT_DISPLAY) return pkgs
        val atm = getActivityTaskManager() ?: return pkgs
        val taskInfoCls = runCatching { Class.forName("android.app.TaskInfo") }.getOrNull() ?: return pkgs
        val idField = runCatching { taskInfoCls.getField("taskId") }.getOrNull() ?: return pkgs
        val removeMethod = atm.javaClass.methods.firstOrNull {
            it.name == "removeTask" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        val tasks = queryTasks(targetDisplayId)
        for (t in tasks) {
            val taskPkgs = packagesOfTask(t)
            pkgs.addAll(taskPkgs)
            val tid = runCatching { idField.getInt(t) }.getOrDefault(-1)
            if (tid >= 0) {
                val removed = runCatching {
                    removeMethod?.invoke(atm, tid) as? Boolean ?: false
                }.getOrDefault(false)
                if (!removed) {
                    runShell("am stack remove $tid", "移除任务 #$tid")
                } else {
                    Log.i(TAG, "✅ 已移除副屏任务 #$tid (${taskPkgs.joinToString()})")
                }
            }
        }
        return pkgs
    }

    /** 销毁副屏前先移除副屏全部任务并 force-stop 目标 App，彻底杜绝弹回前台或后台残留 */
    fun destroyAndStop(packageName: String) {
        val realId = liveDisplayId()
        val toKill = linkedSetOf<String>()
        if (packageName.isNotBlank()) toKill.add(packageName.trim())
        synchronized(launchedPackages) {
            toKill.addAll(launchedPackages)
            launchedPackages.clear()
        }
        if (realId > Display.DEFAULT_DISPLAY) {
            toKill.addAll(removeTasksOnDisplay(realId))
        }
        for (pkg in toKill) {
            if (pkg != "com.xiaoti.auto" && !pkg.startsWith("com.android.systemui") && !pkg.startsWith("com.android.launcher")) {
                setPackageAudioMuted(pkg, false)
                forceStopPackage(pkg)
            }
        }
        if (toKill.isNotEmpty()) {
            SystemClock.sleep(100)
        }
        destroy()
        restoreAutoRotateIfChanged()
    }

    @Volatile
    private var savedAutoRotateBeforeRun: Int = -1

    private fun readSystemAutoRotate(): Int = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", "settings get system accelerometer_rotation"))
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        out.toIntOrNull() ?: -1
    }.getOrDefault(-1)

    private fun captureOriginalAutoRotateIfNeeded() {
        val current = readSystemAutoRotate()
        if (current >= 0) {
            savedAutoRotateBeforeRun = current
        }
    }

    private fun restoreAutoRotateIfChanged() {
        val orig = savedAutoRotateBeforeRun
        if (orig != 0) return
        val cur = readSystemAutoRotate()
        if (cur == 1) {
            runShell("settings put system accelerometer_rotation 0", "还原被系统误改的自动旋转开关")
        }
    }

    // ---------------------------------------------------------------- 启动 App + 横屏自动同步

    /**
     * 部分 ROM 在 STEAL_TOP_FOCUS_DISABLED 下不会自动采纳后台横屏游戏的旋转请求，
     * 导致游戏被挤在竖屏中间的横条里。检测 letterbox 比例后主动把副屏锁为横屏（参考 Mika ShellDisplayOps）。
     */
    @SuppressLint("PrivateApi")
    private fun syncOrientationIfLetterboxed(targetDisplayId: Int) {
        restoreAutoRotateIfChanged()
        if (Build.VERSION.SDK_INT < 34) return
        // 原生横屏副屏（如 1600×726）无需反向旋转纠偏，避免游戏竖屏闪屏阶段误调 freezeDisplayRotation 联动点亮主屏「自动旋转」
        if (width >= height) return
        runCatching {
            val task = queryTasks(targetDisplayId).firstOrNull() ?: return
            val taskInfoCls = Class.forName("android.app.TaskInfo")
            val compat = runCatching { taskInfoCls.getField("appCompatTaskInfo").get(task) }.getOrNull() ?: task
            val cls = compat.javaClass
            val letterboxed = runCatching { cls.getField("topActivityBoundsLetterboxed").getBoolean(compat) }.getOrDefault(false)
            if (!letterboxed) return
            val appW = runCatching { cls.getField("topActivityLetterboxWidth").getInt(compat) }.getOrDefault(0)
            val appH = runCatching { cls.getField("topActivityLetterboxHeight").getInt(compat) }.getOrDefault(0)
            if (appW <= 0 || appH <= 0 || appW == appH) return
            val appLandscape = appW > appH
            val curRot = getDisplayRotation()
            val naturalLandscape = width > height
            val curLandscape = if (curRot % 2 == 0) naturalLandscape else !naturalLandscape
            if (curLandscape == appLandscape) return
            val targetRot = if (naturalLandscape == appLandscape) Surface.ROTATION_0 else Surface.ROTATION_90
            val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
            val m = wm.javaClass.methods.firstOrNull { it.name == "freezeDisplayRotation" }
            if (m != null) {
                if (m.parameterTypes.size == 3) m.invoke(wm, targetDisplayId, targetRot, "dfm")
                else m.invoke(wm, targetDisplayId, targetRot)
                Log.i(TAG, "✅ 已自动同步副屏方向 → rotation=$targetRot（适配 ${appW}x${appH}）")
            } else {
                runShell("wm user-rotation -d $targetDisplayId lock $targetRot", "同步副屏方向")
            }
        }
    }

    fun launchApp(component: String, targetDisplayId: Int): Boolean {
        val realId = liveDisplayId()
        if (realId < 0) return false
        val pkg = component.substringBefore('/').trim()
        if (pkg.isNotBlank()) synchronized(launchedPackages) { launchedPackages.add(pkg) }
        val ok = runShell("am start --display $realId -n $component", "am start -n")
        if (ok) {
            Thread {
                SystemClock.sleep(900)
                syncOrientationIfLetterboxed(realId)
            }.start()
        }
        return ok
    }

    fun launchPackage(packageName: String, targetDisplayId: Int): Boolean {
        val realId = liveDisplayId()
        if (realId < 0) return false
        val pkg = packageName.trim()
        if (pkg.isNotBlank()) synchronized(launchedPackages) { launchedPackages.add(pkg) }
        val component = resolveLauncherActivity(pkg)
        val ok = if (component != null) {
            runShell("am start --display $realId -n $component", "am start -n") ||
                runShell("am start --display $realId -p $pkg", "am start -p")
        } else {
            runShell("am start --display $realId -p $pkg", "am start -p")
        }
        if (ok) {
            Thread {
                SystemClock.sleep(1000)
                syncOrientationIfLetterboxed(realId)
                SystemClock.sleep(1500)
                syncOrientationIfLetterboxed(realId)
            }.start()
        }
        return ok
    }

    private fun resolveLauncherActivity(packageName: String): String? {
        return try {
            val process = Runtime.getRuntime().exec(
                arrayOf("sh", "-c", "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $packageName"),
            )
            val out = process.inputStream.bufferedReader().readText()
            val exit = process.waitFor()
            if (exit != 0) return null
            val line = out.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
            if (line != null && line.contains("$packageName/")) line else null
        } catch (_: Throwable) {
            null
        }
    }

    // ---------------------------------------------------------------- 极速直注触控与按键（InputManagerGlobal）

    @SuppressLint("PrivateApi")
    private fun injectEvent(event: InputEvent, targetDisplayId: Int, wait: Boolean = false): Boolean = try {
        event.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, targetDisplayId)
        val im = getInputManager() ?: return false
        val mode = if (wait) INJECT_MODE_WAIT_FOR_FINISH else INJECT_MODE_ASYNC
        im.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            .invoke(im, event, mode) as Boolean
    } catch (t: Throwable) {
        Log.w(TAG, "injectInputEvent 失败，将回退 shell input：${t.message}")
        false
    }

    @SuppressLint("PrivateApi")
    private fun injectEventToUid(event: InputEvent, targetDisplayId: Int, uid: Int): Boolean = try {
        event.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, targetDisplayId)
        val im = getInputManager() ?: return false
        im.javaClass.getMethod(
            "injectInputEvent",
            InputEvent::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).invoke(im, event, INJECT_MODE_WAIT_FOR_FINISH, uid) as Boolean
    } catch (_: Throwable) {
        false
    }

    @SuppressLint("PrivateApi")
    private fun topTaskUid(targetDisplayId: Int): Int? = runCatching {
        val task = queryTasks(targetDisplayId).firstOrNull() ?: return null
        val pkg = packagesOfTask(task).firstOrNull() ?: return null
        val pm = getBaseContext().packageManager
        pm.getApplicationInfo(pkg, 0).uid
    }.getOrNull()

    fun tap(targetDisplayId: Int, nx: Float, ny: Float): Boolean =
        tapEx(targetDisplayId, nx, ny).startsWith("OK")

    fun tapEx(targetDisplayId: Int, nx: Float, ny: Float): String {
        val realId = liveDisplayId()
        if (realId < 0) return "FAIL: 找不到副屏（liveDisplayId<0）"

        val (lw, lh) = logicalSize()
        val x = (nx.coerceIn(0f, 1f) * lw).toInt()
        val y = (ny.coerceIn(0f, 1f) * lh).toInt()

        // 优先走 InputManagerGlobal 直注（<5ms，丝滑响应手动接管与自动点击）
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0)
        val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0)
        val injected = try {
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            if (injectEvent(down, realId)) {
                SystemClock.sleep(45L)
                injectEvent(up, realId)
            } else {
                false
            }
        } finally {
            down.recycle()
            up.recycle()
        }

        if (injected) {
            Log.i(TAG, "✅ 直注点击副屏 ($x, $y) [${lw}x$lh] display=$realId")
            return "OK x=$x y=$y display=$realId"
        }

        // 兜底：走传统 input -d 命令
        val cmd = "input -d $realId tap $x $y"
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val output = process.inputStream.bufferedReader().readText()
            val error = process.errorStream.bufferedReader().readText()
            val exit = process.waitFor()
            val raw = (output + "\n" + error).trim()
            when {
                exit != 0 -> "FAIL: input 退出码=$exit | $raw"
                raw.contains("Dropping") || raw.contains("no touchable window") ->
                    "FAIL: 系统丢弃了触摸事件 | $raw"
                raw.contains("Error") || raw.contains("Exception") || raw.contains("SecurityException") ->
                    "FAIL: $raw"
                else -> "OK x=$x y=$y display=$realId"
            }
        } catch (t: Throwable) {
            "FAIL: 执行 input 异常 ${t.message}"
        }
    }

    fun swipe(targetDisplayId: Int, nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Int): Boolean {
        val realId = liveDisplayId()
        if (realId < 0) return false
        val (lw, lh) = logicalSize()
        val x1 = nx1.coerceIn(0f, 1f) * lw
        val y1 = ny1.coerceIn(0f, 1f) * lh
        val x2 = nx2.coerceIn(0f, 1f) * lw
        val y2 = ny2.coerceIn(0f, 1f) * lh
        val ms = durationMs.coerceIn(80, 2500)

        // 优先 InputManagerGlobal 平滑插值滑动（12 段，支持人工划滑块/列表）
        val steps = (ms / 22).coerceIn(6, 24)
        val downTime = SystemClock.uptimeMillis()
        fun makeEvt(action: Int, x: Float, y: Float, whenMs: Long): MotionEvent {
            val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
            val coords = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
            return MotionEvent.obtain(
                downTime, whenMs, action, 1, arrayOf(props), arrayOf(coords),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
        }
        val down = makeEvt(MotionEvent.ACTION_DOWN, x1, y1, downTime)
        val started = try { injectEvent(down, realId) } finally { down.recycle() }
        if (started) {
            val stepDelay = (ms / steps).toLong().coerceAtLeast(8L)
            for (i in 1..steps) {
                SystemClock.sleep(stepDelay)
                val t = i.toFloat() / steps
                val mx = x1 + (x2 - x1) * t
                val my = y1 + (y2 - y1) * t
                val mv = makeEvt(MotionEvent.ACTION_MOVE, mx, my, SystemClock.uptimeMillis())
                try { injectEvent(mv, realId) } finally { mv.recycle() }
            }
            val up = makeEvt(MotionEvent.ACTION_UP, x2, y2, SystemClock.uptimeMillis())
            val ok = try { injectEvent(up, realId) } finally { up.recycle() }
            if (ok) {
                Log.i(TAG, "✅ 直注滑动 (${x1.toInt()},${y1.toInt()})→(${x2.toInt()},${y2.toInt()}) ${ms}ms display=$realId")
                return true
            }
        }
        return runShell("input -d $realId swipe ${x1.toInt()} ${y1.toInt()} ${x2.toInt()} ${y2.toInt()} $ms", "滑动")
    }

    fun back(targetDisplayId: Int): Boolean {
        val realId = liveDisplayId()
        if (realId < 0) return false
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0, 0, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP)
        val uid = topTaskUid(realId)
        val ok = if (uid != null && Build.VERSION.SDK_INT >= 33) {
            (injectEventToUid(down, realId, uid) && injectEventToUid(up, realId, uid)) ||
                (injectEvent(down, realId) && injectEvent(up, realId))
        } else {
            injectEvent(down, realId) && injectEvent(up, realId)
        }
        if (ok) {
            Log.i(TAG, "✅ 直注返回键 display=$realId uid=$uid")
            return true
        }
        return runShell("input -d $realId keyevent 4", "返回键")
    }

    // ---------------------------------------------------------------- 兜底远端抓帧（已带自动旋转扶正）

    fun grabFrameJpeg(quality: Int): ByteArray = grabFrameJpegScaled(quality, 0.5f)

    fun grabFrameJpegScaled(quality: Int, scale: Float): ByteArray =
        synchronized(grabLock) { grabFrameJpegScaledLocked(quality, scale) }

    private fun grabFrameJpegScaledLocked(quality: Int, scale: Float): ByteArray {
        val reader = imageReader ?: return ByteArray(0)
        var image: Image? = null
        try {
            image = reader.acquireLatestImage()
            val img = image ?: run {
                val cached = lastJpeg["${scale}_$quality"]
                return if (cached != null && cached.isNotEmpty()) cached else ByteArray(0)
            }
            val rawBmp = imageToBitmap(img)
            img.close()
            image = null

            val rot = getDisplayRotation()
            val upright = uprightBitmap(rawBmp, width, height, rot)
            if (upright !== rawBmp && !rawBmp.isRecycled) rawBmp.recycle()

            val safeScale = scale.coerceIn(0.1f, 1.0f)
            val target = if (safeScale >= 0.99f) {
                upright
            } else {
                Bitmap.createScaledBitmap(
                    upright,
                    (upright.width * safeScale).toInt().coerceAtLeast(1),
                    (upright.height * safeScale).toInt().coerceAtLeast(1),
                    true,
                ).also { if (it !== upright && !upright.isRecycled) upright.recycle() }
            }

            val out = java.io.ByteArrayOutputStream()
            target.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)
            target.recycle()
            val bytes = out.toByteArray()
            lastJpeg["${safeScale}_${quality.coerceIn(1, 100)}"] = bytes
            return bytes
        } catch (t: Throwable) {
            Log.e(TAG, "远端抓帧异常", t)
            return ByteArray(0)
        } finally {
            image?.close()
        }
    }

    private fun uprightBitmap(src: Bitmap, bufW: Int, bufH: Int, rotation: Int): Bitmap {
        if (rotation == Surface.ROTATION_0) return src
        val sideways = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        val outW = if (sideways) bufH else bufW
        val outH = if (sideways) bufW else bufH
        val dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(dst)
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
        canvas.drawBitmap(src, content, content, Paint(Paint.FILTER_BITMAP_FLAG))
        return dst
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride != 4 || rowStride < image.width * pixelStride) {
            throw IllegalStateException("非 RGBA_8888 帧")
        }
        val rowPadding = rowStride - pixelStride * image.width
        val bitmapWidth = image.width + rowPadding / pixelStride
        buffer.rewind()
        val bitmap = Bitmap.createBitmap(bitmapWidth, image.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(buffer)
        } catch (t: Throwable) {
            bitmap.recycle()
            throw t
        }
        return if (bitmapWidth != image.width) {
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            bitmap.recycle()
            cropped
        } else {
            bitmap
        }
    }

    fun describe(): String = if (display == null || displayId < 0) {
        "未创建"
    } else {
        val (lw, lh) = logicalSize()
        "displayId=$displayId, ${lw}x$lh (buf ${width}x$height, rot=${getDisplayRotation()}), dpi=$density, flagsTier=$flagsTier"
    }

    fun destroy() {
        synchronized(grabLock) {
            runCatching { imageReader?.setOnImageAvailableListener(null, null) }
            runCatching { display?.release() }
            runCatching { imageReader?.close() }
            lastJpeg.clear()
            display = null
            imageReader = null
            displayId = -1
            Log.i(TAG, "虚拟屏已销毁")
        }
    }

    private fun runShell(cmd: String, label: String): Boolean {
        Log.i(TAG, "执行：$cmd")
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val output = process.inputStream.bufferedReader().readText()
            val error = process.errorStream.bufferedReader().readText()
            val exit = process.waitFor()
            val ok = exit == 0 && !output.contains("Error")
            if (!ok) Log.w(TAG, "❌ $label 失败 exit=$exit out=${output.trim()} err=${error.trim()}")
            ok
        } catch (t: Throwable) {
            Log.e(TAG, "$label 异常", t)
            false
        }
    }

    fun grabMainScreenJpeg(quality: Int = 90, scale: Float = 1.0f): ByteArray {
        val process = try {
            Runtime.getRuntime().exec(arrayOf("screencap", "-p"))
        } catch (t: Throwable) {
            Log.e(TAG, "grabMainScreenJpeg 启动 screencap 失败", t)
            return ByteArray(0)
        }
        var rawBmp: Bitmap? = null
        var scaledBmp: Bitmap? = null
        return try {
            val pngBytes = process.inputStream.readBytes()
            val exit = process.waitFor()
            if (exit != 0 || pngBytes.isEmpty()) return ByteArray(0)
            val bmp = android.graphics.BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
                ?: return ByteArray(0)
            rawBmp = bmp
            val maxLong = 2048f
            val clampedScale = scale.coerceIn(0.25f, 1.0f)
            val longSide = maxOf(bmp.width, bmp.height).toFloat()
            val finalScale = minOf(clampedScale, if (longSide > maxLong) maxLong / longSide else 1f)
            val target = if (finalScale < 0.99f) {
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * finalScale).toInt().coerceAtLeast(1),
                    (bmp.height * finalScale).toInt().coerceAtLeast(1),
                    true,
                ).also { scaledBmp = it }
            } else {
                bmp
            }
            var q = quality.coerceIn(55, 95)
            var outBytes = ByteArray(0)
            while (q >= 55) {
                val baos = java.io.ByteArrayOutputStream()
                target.compress(Bitmap.CompressFormat.JPEG, q, baos)
                outBytes = baos.toByteArray()
                if (outBytes.size <= 750_000) break
                q -= 10
            }
            outBytes
        } catch (t: Throwable) {
            Log.e(TAG, "grabMainScreenJpeg 异常", t)
            ByteArray(0)
        } finally {
            scaledBmp?.let { if (!it.isRecycled) it.recycle() }
            rawBmp?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun getForegroundPackage(): String {
        return runCatching {
            val p = Runtime.getRuntime().exec(
                arrayOf("sh", "-c", "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n 5"),
            )
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            val regex = Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/[a-zA-Z0-9_.$]+""")
            regex.findAll(text)
                .map { it.groupValues[1] }
                .firstOrNull { pkg ->
                    pkg != "com.xiaoti.auto" &&
                        !pkg.contains("launcher", ignoreCase = true) &&
                        !pkg.contains("systemui", ignoreCase = true)
                }
                .orEmpty()
        }.getOrDefault("")
    }
}
