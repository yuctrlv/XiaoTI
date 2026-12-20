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
    @Volatile
    private var mainDisplayMode: Boolean = false
    @Volatile
    private var lastMainFrameSize: Pair<Int, Int>? = null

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
        if (mainDisplayMode) return Display.DEFAULT_DISPLAY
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
        if (mainDisplayMode) return mainDisplayLogicalSize()
        val rot = getDisplayRotation()
        return if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            height to width
        } else {
            width to height
        }
    }

    /** 主屏（Display 0）当前的真实旋转后宽高（优先取最近主屏截图原子快照，兜底 Display.getRealSize） */
    private fun mainDisplayLogicalSize(): Pair<Int, Int> {
        lastMainFrameSize?.let { (fw, fh) ->
            if (fw > 0 && fh > 0) return fw to fh
        }
        val pt = android.graphics.Point()
        val ok = runCatching {
            @Suppress("DEPRECATION")
            getDisplayManager().getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(pt)
            pt.x > 0 && pt.y > 0
        }.getOrDefault(false)
        return if (ok) pt.x to pt.y else 1080 to 2400
    }

    /** 切换到主屏直跑模式（直接操作 Display 0，不建虚拟副屏，用于副屏不兼容的机型） */
    fun attachMainDisplay(): Int {
        destroy()
        mainDisplayMode = true
        displayId = Display.DEFAULT_DISPLAY
        lastMainFrameSize = null
        captureOriginalAutoRotateIfNeeded()
        val pt = android.graphics.Point()
        val metrics = android.util.DisplayMetrics()
        runCatching {
            val d = getDisplayManager().getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION")
            d?.getRealSize(pt)
            @Suppress("DEPRECATION")
            d?.getRealMetrics(metrics)
        }
        this.width = pt.x.takeIf { it > 0 } ?: 1080
        this.height = pt.y.takeIf { it > 0 } ?: 2400
        this.density = metrics.densityDpi.takeIf { it > 0 } ?: 420
        Log.i(TAG, "✅ 已启用主屏直跑模式 | displayId=0 ${width}x$height dpi=$density")
        return Display.DEFAULT_DISPLAY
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
        val cmd = if (realId == Display.DEFAULT_DISPLAY) {
            "am start -n $component"
        } else {
            "am start --display $realId -n $component"
        }
        val ok = runShell(cmd, "am start -n")
        if (ok && realId > Display.DEFAULT_DISPLAY) {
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
        val dispArg = if (realId == Display.DEFAULT_DISPLAY) "" else " --display $realId"
        val ok = if (component != null) {
            runShell("am start$dispArg -n $component", "am start -n") ||
                runShell("am start$dispArg -p $pkg", "am start -p")
        } else {
            runShell("am start$dispArg -p $pkg", "am start -p")
        }
        if (ok && realId > Display.DEFAULT_DISPLAY) {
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

    /** 校验主屏（Display 0）当前顶层应用是否允许被自动化点击，防止用户切回微信/桌面后被误点 */
    private fun isMainForegroundAllowedForRun(allowQqOnly: Boolean = false): Pair<Boolean, String> {
        val fg = topPackageOnMainDisplay()
        if (fg.isBlank()) return true to ""
        if (allowQqOnly) {
            return (fg == "com.tencent.mobileqq") to fg
        }
        val allowed = fg == "com.tencent.mobileqq" ||
            fg == "com.tencent.tmgp.dfm" ||
            synchronized(launchedPackages) { fg in launchedPackages }
        return allowed to fg
    }

    /** 在不干扰虚拟副屏的前提下，临时向主屏（Display 0）注入一次点击（用于 HyperOS 跨屏 QQ 授权接力） */
    fun tapMainScreenEx(nx: Float, ny: Float): String {
        val (okFg, fg) = isMainForegroundAllowedForRun(allowQqOnly = true)
        if (!okFg) {
            Log.w(TAG, "主屏已离开 QQ 授权页（当前=$fg），已丢弃本次主屏接力点击")
            return "FAIL: 主屏已离开 QQ（当前：$fg）"
        }
        val (lw, lh) = mainDisplayLogicalSize()
        return tapOnDisplayId(Display.DEFAULT_DISPLAY, lw, lh, nx, ny, label = "主屏接力")
    }

    fun tapEx(targetDisplayId: Int, nx: Float, ny: Float): String {
        val realId = liveDisplayId()
        if (realId < 0) return "FAIL: 找不到副屏（liveDisplayId<0）"
        if (mainDisplayMode) {
            val (okFg, fg) = isMainForegroundAllowedForRun(allowQqOnly = false)
            if (!okFg) {
                Log.w(TAG, "主屏直跑已切离目标应用（当前=$fg），已跳过本次点击")
                return "FAIL: 主屏已切至其他应用（$fg），暂停点击"
            }
        }
        val (lw, lh) = logicalSize()
        return tapOnDisplayId(realId, lw, lh, nx, ny, label = if (realId == Display.DEFAULT_DISPLAY) "主屏" else "副屏")
    }

    private fun tapOnDisplayId(realId: Int, lw: Int, lh: Int, nx: Float, ny: Float, label: String): String {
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
            Log.i(TAG, "✅ 直注点击$label ($x, $y) [${lw}x$lh] display=$realId")
            return "OK x=$x y=$y display=$realId"
        }

        // 兜底：走传统 input 命令（Display 0 省略 -d 兼容 Android 8/9 老机）
        val cmd = if (realId == Display.DEFAULT_DISPLAY) {
            "input tap $x $y"
        } else {
            "input -d $realId tap $x $y"
        }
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
        if (mainDisplayMode) {
            val (okFg, fg) = isMainForegroundAllowedForRun(allowQqOnly = false)
            if (!okFg) {
                Log.w(TAG, "主屏直跑已切离目标应用（当前=$fg），已跳过本次滑动")
                return false
            }
        }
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
        val swipeCmd = if (realId == Display.DEFAULT_DISPLAY) {
            "input swipe ${x1.toInt()} ${y1.toInt()} ${x2.toInt()} ${y2.toInt()} $ms"
        } else {
            "input -d $realId swipe ${x1.toInt()} ${y1.toInt()} ${x2.toInt()} ${y2.toInt()} $ms"
        }
        return runShell(swipeCmd, "滑动")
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
        val backCmd = if (realId == Display.DEFAULT_DISPLAY) "input keyevent 4" else "input -d $realId keyevent 4"
        return runShell(backCmd, "返回键")
    }

    // ---------------------------------------------------------------- 兜底远端抓帧（已带自动旋转扶正）

    fun grabFrameJpeg(quality: Int): ByteArray = grabFrameJpegScaled(quality, 0.5f)

    fun grabFrameJpegScaled(quality: Int, scale: Float): ByteArray =
        synchronized(grabLock) { grabFrameJpegScaledLocked(quality, scale) }

    private fun grabFrameJpegScaledLocked(quality: Int, scale: Float): ByteArray {
        if (mainDisplayMode) {
            return grabMainScreenJpeg(quality, scale)
        }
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

    fun describe(): String = when {
        mainDisplayMode -> {
            val (lw, lh) = logicalSize()
            "主屏直跑 (displayId=0, ${lw}x$lh)"
        }
        display == null || displayId < 0 -> "未创建"
        else -> {
            val (lw, lh) = logicalSize()
            "displayId=$displayId, ${lw}x$lh (buf ${width}x$height, rot=${getDisplayRotation()}), dpi=$density, flagsTier=$flagsTier"
        }
    }

    fun destroy() {
        synchronized(grabLock) {
            runCatching { imageReader?.setOnImageAvailableListener(null, null) }
            runCatching { display?.release() }
            runCatching { imageReader?.close() }
            lastJpeg.clear()
            display = null
            imageReader = null
            mainDisplayMode = false
            lastMainFrameSize = null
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

    /** 带 3 秒超时与自动流清理的子进程执行，防止 screencap 异常卡死永久占锁 */
    private fun execStdoutWithTimeout(cmd: Array<String>, timeoutMs: Long = 3_000L): ByteArray? {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(*cmd).start()
            val p = proc
            // 后台排空 stderr 避免管道写满阻塞
            val errDrainer = Thread { runCatching { p.errorStream.use { it.readBytes() } } }.apply {
                isDaemon = true
                start()
            }
            var outBytes: ByteArray? = null
            val reader = Thread {
                outBytes = runCatching { p.inputStream.use { it.readBytes() } }.getOrNull()
            }.apply {
                isDaemon = true
                start()
            }
            val finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroyForcibly()
                Log.w(TAG, "命令超时（>${timeoutMs}ms）已强杀：${cmd.joinToString(" ")}")
                return null
            }
            reader.join(500)
            errDrainer.join(200)
            if (p.exitValue() == 0) outBytes else null
        } catch (t: Throwable) {
            Log.w(TAG, "执行命令异常：${cmd.joinToString(" ")} | ${t.message}")
            null
        } finally {
            proc?.let { p ->
                runCatching { p.inputStream.close() }
                runCatching { p.errorStream.close() }
                runCatching { p.outputStream.close() }
                if (p.isAlive) runCatching { p.destroyForcibly() }
            }
        }
    }

    /**
     * 极速抓取主屏原始 RGBA 帧并直接抽样缩放到目标尺寸（免去 14MB 大图分配与整图缩放），
     * 同时原子记录未缩放的真实物理宽高供点击坐标换算；异常或超时自动回退 screencap -p。
     */
    private fun captureMainScreenBitmap(maxLong: Float = 1600f, scale: Float = 1.0f): Bitmap? {
        runCatching {
            val raw = execStdoutWithTimeout(arrayOf("screencap"), timeoutMs = 3_000L)
            if (raw != null && raw.size >= 16) {
                fun le32(off: Int): Int =
                    (raw[off].toInt() and 0xFF) or
                        ((raw[off + 1].toInt() and 0xFF) shl 8) or
                        ((raw[off + 2].toInt() and 0xFF) shl 16) or
                        ((raw[off + 3].toInt() and 0xFF) shl 24)
                val w = le32(0)
                val h = le32(4)
                val fmt = le32(8)
                if (w in 120..8192 && h in 120..8192 && fmt == 1) {
                    val expectedPixels = w.toLong() * h.toLong() * 4L
                    val headerSize = raw.size.toLong() - expectedPixels
                    if (headerSize == 12L || headerSize == 16L) {
                        lastMainFrameSize = w to h
                        val hdr = headerSize.toInt()
                        val clampedScale = scale.coerceIn(0.25f, 1.0f)
                        val longSide = maxOf(w, h).toFloat()
                        val finalScale = minOf(clampedScale, if (longSide > maxLong) maxLong / longSide else 1f)
                        if (finalScale >= 0.99f) {
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(raw, hdr, expectedPixels.toInt()))
                            return bmp
                        }
                        val dstW = (w * finalScale).toInt().coerceAtLeast(1)
                        val dstH = (h * finalScale).toInt().coerceAtLeast(1)
                        val pixels = IntArray(dstW * dstH)
                        val xMap = IntArray(dstW) { dx -> ((dx.toLong() * w) / dstW).toInt().coerceIn(0, w - 1) * 4 }
                        val rowBytes = w * 4
                        var dstIdx = 0
                        for (dy in 0 until dstH) {
                            val sy = ((dy.toLong() * h) / dstH).toInt().coerceIn(0, h - 1)
                            val rowOff = hdr + sy * rowBytes
                            for (dx in 0 until dstW) {
                                val off = rowOff + xMap[dx]
                                val r = raw[off].toInt() and 0xFF
                                val g = raw[off + 1].toInt() and 0xFF
                                val b = raw[off + 2].toInt() and 0xFF
                                pixels[dstIdx++] = -0x1000000 or (r shl 16) or (g shl 8) or b
                            }
                        }
                        return Bitmap.createBitmap(pixels, dstW, dstH, Bitmap.Config.ARGB_8888)
                    }
                }
            }
        }
        return runCatching {
            val pngBytes = execStdoutWithTimeout(arrayOf("screencap", "-p"), timeoutMs = 4_000L)
            if (pngBytes == null || pngBytes.isEmpty()) return@runCatching null
            val bmp = android.graphics.BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
                ?: return@runCatching null
            lastMainFrameSize = bmp.width to bmp.height
            val clampedScale = scale.coerceIn(0.25f, 1.0f)
            val longSide = maxOf(bmp.width, bmp.height).toFloat()
            val finalScale = minOf(clampedScale, if (longSide > maxLong) maxLong / longSide else 1f)
            if (finalScale < 0.99f) {
                val scaled = Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * finalScale).toInt().coerceAtLeast(1),
                    (bmp.height * finalScale).toInt().coerceAtLeast(1),
                    true,
                )
                if (scaled !== bmp && !bmp.isRecycled) bmp.recycle()
                scaled
            } else {
                bmp
            }
        }.getOrNull()
    }

    fun grabMainScreenJpeg(quality: Int = 82, scale: Float = 1.0f): ByteArray {
        var target: Bitmap? = null
        return try {
            val bmp = captureMainScreenBitmap(maxLong = 1600f, scale = scale) ?: return ByteArray(0)
            target = bmp
            var q = quality.coerceIn(55, 92)
            var outBytes = ByteArray(0)
            while (q >= 55) {
                val baos = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, q, baos)
                outBytes = baos.toByteArray()
                if (outBytes.size <= 750_000) break
                q -= 10
            }
            outBytes
        } catch (t: Throwable) {
            Log.e(TAG, "grabMainScreenJpeg 异常", t)
            ByteArray(0)
        } finally {
            target?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /** 严格读取 Display 0（主屏）顶层任务包名；绝不把副屏里的应用误报成主屏前景 */
    private fun topPackageOnMainDisplay(): String {
        val mainTasks = queryTasks(Display.DEFAULT_DISPLAY)
        if (mainTasks.isNotEmpty()) {
            return packagesOfTask(mainTasks.first()).firstOrNull().orEmpty()
        }
        return ""
    }

    fun getForegroundPackage(): String {
        val mainTasks = queryTasks(Display.DEFAULT_DISPLAY)
        if (mainTasks.isNotEmpty()) {
            val mainTop = packagesOfTask(mainTasks.first()).firstOrNull().orEmpty()
            return if (mainTop.isNotBlank() &&
                mainTop != "com.xiaoti.auto" &&
                !mainTop.contains("launcher", ignoreCase = true) &&
                !mainTop.contains("systemui", ignoreCase = true)
            ) {
                mainTop
            } else {
                // 主屏明确处于桌面/小替/系统界面，直接返回空，绝不退回跨屏 dumpsys 误读副屏中的 QQ
                ""
            }
        }
        // 仅在老系统 queryTasks 不可用且无虚拟副屏时兜底 dumpsys
        if (display != null && !mainDisplayMode) return ""
        return runCatching {
            val out = execStdoutWithTimeout(
                arrayOf("sh", "-c", "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n 5"),
                timeoutMs = 2_000L,
            )?.toString(Charsets.UTF_8).orEmpty()
            val regex = Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/[a-zA-Z0-9_.$]+""")
            regex.findAll(out)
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
