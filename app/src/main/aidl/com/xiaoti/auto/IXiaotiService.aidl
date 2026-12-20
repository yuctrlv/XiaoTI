//
// 注意：要么所有方法都写事务号，要么都不写。
// destroy() 必须写 16777114（Shizuku 约定）。
package com.xiaoti.auto;

import android.view.Surface;

interface IXiaotiService {

    /** 旧接口保留兼容：服务端自建 ImageReader 创建虚拟屏 */
    int createVirtualDisplay(int width, int height, int densityDpi) = 1;

    /** 销毁虚拟屏 */
    void destroyVirtualDisplay() = 2;

    /** 当前虚拟屏的 displayId，没有则 -1 */
    int getDisplayId() = 3;

    /** 一段可读的屏信息，用于 UI 展示 */
    String getDisplayInfo() = 4;

    /** 在指定 displayId 上启动 App（走 am start --display），返回是否成功 */
    boolean launchApp(String component, int displayId) = 5;

    /** 兜底抓预览 JPEG（远端 ImageReader 模式使用） */
    byte[] grabFrameJpeg(int quality) = 7;

    /** 在虚拟屏上点一下（逻辑比例坐标 0~1，自动适配横竖屏旋转） */
    boolean tap(int displayId, float nx, float ny) = 8;

    /** 兜底抓原尺寸 JPEG（远端 ImageReader 模式使用） */
    byte[] grabFrameJpegScaled(int quality, float scale) = 9;

    /** 只给包名，自动解析启动页并拉起到副屏 */
    boolean launchPackage(String packageName, int displayId) = 10;

    /** 在虚拟屏上按返回键（优先定向注入到副屏顶层应用） */
    boolean back(int displayId) = 11;

    /** 在虚拟屏上滑一下（逻辑比例坐标 0~1，走 InputManagerGlobal 平滑直注） */
    boolean swipe(int displayId, float nx1, float ny1, float nx2, float ny2, int durationMs) = 12;

    /** 在虚拟屏上点一下并返回真实注入回执 */
    String tapEx(int displayId, float nx, float ny) = 13;

    /** 截取手机主屏（Display 0）并压缩为 JPEG（<750KB），供全局框选使用 */
    byte[] grabMainScreenJpeg(int quality, float scale) = 14;

    /** 查询当前主屏前台应用包名 */
    String getForegroundPackage() = 15;

    /**
     * 高帧率直连建屏（参考 Mika AgentDisplay）：
     * 由 App 进程创建 ImageReader 并把 Surface 跨 Binder 传入，系统 GPU 直接渲染到 App 内存，
     * 零 JPEG 编解码、零跨进程字节拷贝，实现 15~20 FPS 丝滑小窗预览与 ~5ms 识图取帧。
     */
    int createVirtualDisplayWithSurface(in Surface surface, int width, int height, int densityDpi) = 16;

    /** 读取虚拟屏当前旋转角度（Surface.ROTATION_0=0, 90=1, 180=2, 270=3） */
    int getDisplayRotation() = 17;

    /** 检查目标包名当前是否正在手机主屏（Display 0）运行，防止冲突黑屏/卡死 */
    boolean isPackageRunningOnMain(String packageName) = 18;

    /** 强行停止目标包名（am force-stop），用于冷启动或结束清理 */
    boolean forceStopPackage(String packageName) = 19;

    /** 结束副屏并彻底关闭副屏上的目标应用任务与进程，防止弹回前台或挂后台耗电 */
    void destroyVirtualDisplayAndStop(String packageName) = 20;

    /** 通过 appops 单独控制目标包名的播放音频与音频焦点权限（不影响主屏其他应用） */
    boolean setPackageAudioMuted(String packageName, boolean muted) = 21;

    /** 切换到主屏直跑模式（直接操作 Display 0，不创建虚拟副屏），返回 0 */
    int attachMainDisplay() = 22;

    /** 在保持虚拟副屏存活的前提下，临时向主屏（Display 0）注入一次点击（用于 HyperOS 跨屏 QQ 授权接力） */
    String tapMainScreenEx(float nx, float ny) = 23;

    // Shizuku 约定事务码
    oneway void destroy() = 16777114;
}
