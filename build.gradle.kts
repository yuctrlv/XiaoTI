// 根构建配置
// 只声明插件版本，apply false 表示这里不应用，交给 app 模块应用。
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    // Kotlin 2.x 起 Compose 编译器由独立插件提供，必须显式声明
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21" apply false
}
