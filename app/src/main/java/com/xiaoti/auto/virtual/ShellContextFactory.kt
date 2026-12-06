package com.xiaoti.auto.virtual

import android.annotation.SuppressLint
import android.content.Context
import java.lang.reflect.Method

/**
 * 在 UserService（跑在 root/shell 进程，不是普通 App 进程）里构造一个「能用」的 Context。
 *
 * 为什么需要它：
 * UserService 进程不属于任何 App，Android 没有给它准备 Application/ActivityThread，
 * 所以直接调 context.getSystemService(...) 可能返回 null 或者直接崩。
 * 解决办法是反射造一个 ActivityThread 单例，再拿它的 systemContext。
 *
 * 这套写法参考自 ShadowAuto / vdisplay-android 这类项目，属于「能在真机上跑」的土办法，
 * 不是官方 API。这里我只取最小必要部分。
 */
object ShellContextFactory {

    private const val TAG = "XiaoTi-Virtual"

    @Volatile
    private var cached: Context? = null

    fun create(): Context {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val ctx = buildSystemContext()
            cached = ctx
            return ctx
        }
    }

    // 抑制 SoonBlockedPrivateApi 是因为下面碰的 mSystemThread 是隐藏字段，
    // targetSdk 36 会挡住它；那里已经用 runCatching 兜住「拿不到就算了」，
    // 报错也只会少一个标志位。不是漏改，是已知且接受的。
    @SuppressLint("SoonBlockedPrivateApi")
    private fun buildSystemContext(): Context {
        // ① 造一个 ActivityThread 实例，并塞进它的静态字段 sCurrentActivityThread
        val atClass = Class.forName("android.app.ActivityThread")
        val ctor = atClass.getDeclaredConstructor()
        ctor.isAccessible = true
        val activityThread = ctor.newInstance()

        val currentField = atClass.getDeclaredField("sCurrentActivityThread")
        currentField.isAccessible = true
        currentField.set(null, activityThread)

        // ② 标记成「系统线程」，部分系统服务初始化时会检查这个标志
        //
        // mSystemThread 是隐藏字段，targetSdk 36 上会被 hidden-API 策略挡住。
        // 挡住的后果只是「这句没生效」，不是崩 —— 所以老老实实包在 runCatching 里，
        // 拿不到就算了，下面拿 systemContext 那一步才是必须成功的。
        runCatching {
            val systemThreadField = atClass.getDeclaredField("mSystemThread")
            systemThreadField.isAccessible = true
            systemThreadField.setBoolean(activityThread, true)
        }

        // ③ 拿 systemContext，这是一个 uid 为 system 的合法 Context
        val method: Method = atClass.getDeclaredMethod("getSystemContext")
        method.isAccessible = true
        return method.invoke(activityThread) as Context
    }
}
