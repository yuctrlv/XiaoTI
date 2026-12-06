package com.xiaoti.auto.shizuku

import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

/**
 * 第 1 步的核心：把「Shizuku 是否可用 / 是否已授权」这件事封装成一个可观察的状态机。
 *
 * Shizuku 的三层状态，必须严格按顺序判断：
 * 1. binder 是否到达  —— Shizuku 服务没启动时，binder 就是 null，此时调用任何 API 都会抛
 *                        IllegalStateException("binder haven't been received")
 * 2. 是否已授权        —— checkSelfPermission()
 * 3. 是否需要弹授权框  —— requestPermission()
 */
object ShizukuGate {

    private const val TAG = "XiaoTi-Shizuku"

    /** 授权请求码，随便定，只要回调和请求时一致即可 */
    private const val REQUEST_CODE_PERMISSION = 0x1001

    /** 状态枚举：给 UI 直接渲染用，避免 UI 里写一堆 if */
    enum class State {
        /** Shizuku 服务没起来 / 没装 */
        UNAVAILABLE,
        /** 服务在跑，但 App 还没拿到授权 */
        UNAUTHORIZED,
        /** 服务在跑，且已授权，可以开始用 shell 权限 */
        READY,
        /** 用户选了「拒绝且不再询问」，只能去设置里手动开 */
        DENIED_FOREVER,
    }

    data class Status(
        val state: State = State.UNAVAILABLE,
        val detail: String = "尚未检测",
        /** Shizuku 服务端版本，0 表示未知 */
        val serverVersion: Int = -1,
        /** 2000 = ADB 授权，0 = root 授权 */
        val uid: Int = -1,
        /** ADB 授权时通常是 u:r:shell:s0 */
        val seLinuxContext: String? = null,
    ) {
        /** 是否真的拿到了 shell 等同权限 */
        val hasShellPower: Boolean
            get() = state == State.READY && (uid == 2000 || uid == 0)
    }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var listenersRegistered = false

    // ===== 回调实现 =====

    /**
     * binder 到达回调。用 Sticky 版本：如果注册时 binder 已经在了，会立刻回调一次，
     * 这样冷启动和热启动走同一条路径，不用区分。
     */
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "binder 已到达，开始检查授权状态")
        refresh("binder 到达")
    }

    /** binder 断开（用户停掉 Shizuku / Shizuku 崩溃），必须把状态打回 UNAVAILABLE */
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "binder 已断开，Shizuku 服务不可用")
        _status.value = Status(State.UNAVAILABLE, "Shizuku binder 已断开，请启动 Shizuku 服务")
    }

    /** 授权结果回调 */
    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode != REQUEST_CODE_PERMISSION) return@OnRequestPermissionResultListener
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                Log.i(TAG, "用户已授予 Shizuku 权限")
                refresh("授权回调 GRANTED")
            } else {
                Log.w(TAG, "用户拒绝了 Shizuku 权限")
                _status.value = _status.value.copy(
                    state = State.UNAUTHORIZED,
                    detail = "用户拒绝了授权，可再次点击申请",
                )
            }
        }

    /**
     * 注册所有监听。必须在 Activity onCreate 里调一次。
     * 注意：Shizuku 的 listener 不会自动去重，重复注册会重复回调，用 flag 兜住。
     */
    fun init() {
        if (listenersRegistered) {
            refresh("已注册过，仅刷新")
            return
        }
        listenersRegistered = true

        // 先加普通的，再加 sticky，避免某些老版本重复回调两次（sticky 已包含立即回调语义）
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)

        Log.i(TAG, "Shizuku listener 注册完成，当前 pingBinder=${Shizuku.pingBinder()}")
        // 注册后立刻主动查一次，覆盖「listener 已注册但 binder 早就在」的边界
        mainHandler.post { refresh("init 主动刷新") }
    }

    /** Activity 销毁时调用，防止内存泄漏和重复回调 */
    fun release() {
        if (!listenersRegistered) return
        listenersRegistered = false
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
        Log.i(TAG, "Shizuku listener 已注销")
    }

    /**
     * 刷新状态。这个函数是整个第 1 步的核心逻辑，官方推荐的判断顺序就在这里。
     * 关键点：**先判断 pingBinder() 再调任何 API**，否则会抛 IllegalStateException。
     */
    fun refresh(reason: String = "手动刷新") {
        Log.d(TAG, "refresh 触发，原因=$reason")

        // ① 检查 binder。pingBinder 内部已经做了 null 判断和存活判断
        if (!Shizuku.pingBinder()) {
            _status.value = Status(
                state = State.UNAVAILABLE,
                detail = "连不上 Shizuku 服务。请确认：已安装 Shizuku、已通过 ADB/root 启动服务",
            )
            Log.w(TAG, "pingBinder=false，Shizuku 不可用")
            return
        }

        // ② 老版本（pre-v11）权限模型不同，这里直接当不可用处理，M0 不兼容
        if (Shizuku.isPreV11()) {
            _status.value = Status(
                state = State.UNAVAILABLE,
                detail = "Shizuku 版本过旧（pre-v11），请升级到 13.x",
            )
            return
        }

        val version = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val seContext = runCatching { Shizuku.getSELinuxContext() }.getOrNull()

        // ③ 检查授权
        val granted = runCatching { Shizuku.checkSelfPermission() }
            .getOrDefault(PackageManager.PERMISSION_DENIED)

        if (granted == PackageManager.PERMISSION_GRANTED) {
            val newStatus = Status(
                state = State.READY,
                detail = if (uid == 0) "已拿到 root 权限" else "已拿到 shell 权限（ADB 模式）",
                serverVersion = version,
                uid = uid,
                seLinuxContext = seContext,
            )
            _status.value = newStatus
            // ===== 第 1 步验收就靠这行日志 =====
            Log.i(
                TAG,
                "✅ 已拿到 shell 权限 | uid=$uid version=$version seLinux=$seContext",
            )
            return
        }

        // ④ 未授权，区分「还能弹框」和「被永久拒绝」
        val deniedForever = runCatching { Shizuku.shouldShowRequestPermissionRationale() }
            .getOrDefault(false)

        _status.value = Status(
            state = if (deniedForever) State.DENIED_FOREVER else State.UNAUTHORIZED,
            detail = if (deniedForever) {
                "权限被永久拒绝。请到 Shizuku App 里手动为本应用授权"
            } else {
                "Shizuku 服务正常，等待授权"
            },
            serverVersion = version,
            uid = uid,
            seLinuxContext = seContext,
        )
        Log.i(TAG, "Shizuku 可用但未授权，deniedForever=$deniedForever")
    }

    /**
     * 申请授权。只有在状态为 UNAUTHORIZED 时调用才有效；
     * DENIED_FOREVER 时调用不会弹框，必须引导用户去 Shizuku App 里手动开。
     */
    fun requestPermission() {
        if (!Shizuku.pingBinder()) {
            _status.value = _status.value.copy(
                state = State.UNAVAILABLE,
                detail = "Shizuku 服务未运行，无法申请授权",
            )
            return
        }
        Log.i(TAG, "调用 requestPermission($REQUEST_CODE_PERMISSION)")
        runCatching { Shizuku.requestPermission(REQUEST_CODE_PERMISSION) }
            .onFailure {
                Log.e(TAG, "requestPermission 失败", it)
                _status.value = _status.value.copy(detail = "申请授权异常：${it.message}")
            }
    }
}
