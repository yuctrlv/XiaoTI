package com.xiaoti.auto.ui

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xiaoti.auto.settings.AppSettings
import top.yukonga.miuix.kmp.basic.Text

/**
 * LSPosed 风格双主题设计系统（彻底零假 3D 阴影厚边、零卡通边框）：
 * 1. MATERIAL_YOU：LSPosed 经典 Material 3（Android 12+ 莫奈动态取色 / 柔和森林绿兜底 + 色调卡片）
 * 2. HYPEROS：澎湃 / MIUI 极简分组风（浅色 #F7F7F7 底 + 纯白无描边分组卡；深色纯黑 #000000 AMOLED + #1C1C1E 卡片）
 *
 * 所有弹窗严格使用原生 Compose Dialog，绝不触碰会抛 No NavigationEventDispatcher 的 Miuix SuperDialog/BottomSheet。
 */
@Immutable
data class LspColors(
    val style: AppSettings.UiStyle,
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val surfaceSubtle: Color,
    val outline: Color,
    val divider: Color,
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val error: Color,
    val errorContainer: Color,
    val onErrorContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val cardRadius: Dp,
    val navIndicator: Color,
)

private val Md3GreenLight = lightColorScheme(
    primary = Color(0xFF146C43),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA7F3D0),
    onPrimaryContainer = Color(0xFF064E3B),
    secondary = Color(0xFF4D6357),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD0E8D9),
    onSecondaryContainer = Color(0xFF0A1F16),
    background = Color(0xFFF6FAF7),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE7EFEA),
    onSurface = Color(0xFF171D1A),
    onSurfaceVariant = Color(0xFF424944),
    outline = Color(0xFFCFD8D2),
    error = Color(0xFFBA1A1A),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val Md3GreenDark = darkColorScheme(
    primary = Color(0xFF6EE7B7),
    onPrimary = Color(0xFF003822),
    primaryContainer = Color(0xFF0E5133),
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = Color(0xFFB4CCB9),
    onSecondary = Color(0xFF20352A),
    secondaryContainer = Color(0xFF364B3F),
    onSecondaryContainer = Color(0xFFD0E8D9),
    background = Color(0xFF101412),
    surface = Color(0xFF181D1A),
    surfaceVariant = Color(0xFF222925),
    onSurface = Color(0xFFE1E3DF),
    onSurfaceVariant = Color(0xFFC0C9C2),
    outline = Color(0xFF3B453F),
    error = Color(0xFFFFB4AB),
    errorContainer = Color(0xFF690005),
    onErrorContainer = Color(0xFFFFDAD6),
)

val LocalLspColors = staticCompositionLocalOf {
    buildLspColors(AppSettings.UiStyle.MATERIAL_YOU, false, Md3GreenLight)
}

object LspTheme {
    val colors: LspColors
        @Composable get() = LocalLspColors.current
}

private data class AccentPalette(
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val navIndicator: Color,
)

private fun accentPaletteFor(
    accent: AppSettings.AccentColor,
    dark: Boolean,
    m3: androidx.compose.material3.ColorScheme,
): AccentPalette = when (accent) {
    AppSettings.AccentColor.SYSTEM_WALLPAPER -> AccentPalette(
        primary = m3.primary,
        onPrimary = m3.onPrimary,
        primaryContainer = m3.primaryContainer,
        onPrimaryContainer = m3.onPrimaryContainer,
        navIndicator = m3.primaryContainer,
    )
    AppSettings.AccentColor.TACTICAL_GREEN -> if (dark) AccentPalette(
        primary = Color(0xFF34C759),
        onPrimary = Color(0xFF003819),
        primaryContainer = Color(0xFF143524),
        onPrimaryContainer = Color(0xFF6EE7B7),
        navIndicator = Color(0xFF163826),
    ) else AccentPalette(
        primary = Color(0xFF0D8A4E),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFE4F7ED),
        onPrimaryContainer = Color(0xFF0A663A),
        navIndicator = Color(0xFFE2F6EC),
    )
    AppSettings.AccentColor.OCEAN_BLUE -> if (dark) AccentPalette(
        primary = Color(0xFF4FA3FF),
        onPrimary = Color(0xFF002D5A),
        primaryContainer = Color(0xFF132D4A),
        onPrimaryContainer = Color(0xFFB5D8FF),
        navIndicator = Color(0xFF163556),
    ) else AccentPalette(
        primary = Color(0xFF1565C0),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFE3F1FF),
        onPrimaryContainer = Color(0xFF0D47A1),
        navIndicator = Color(0xFFDBEBFD),
    )
    AppSettings.AccentColor.HACHIWARE_BLUE -> if (dark) AccentPalette(
        primary = Color(0xFF7EB6E6),
        onPrimary = Color(0xFF082D49),
        primaryContainer = Color(0xFF1A3347),
        onPrimaryContainer = Color(0xFFCDE6FA),
        navIndicator = Color(0xFF1E3B52),
    ) else AccentPalette(
        primary = Color(0xFF3A7CB8),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFE6F2FC),
        onPrimaryContainer = Color(0xFF21527D),
        navIndicator = Color(0xFFDCECF9),
    )
    AppSettings.AccentColor.AMBER -> if (dark) AccentPalette(
        primary = Color(0xFFFFB020),
        onPrimary = Color(0xFF422700),
        primaryContainer = Color(0xFF3D2A0D),
        onPrimaryContainer = Color(0xFFFFDEA6),
        navIndicator = Color(0xFF443010),
    ) else AccentPalette(
        primary = Color(0xFFB26A00),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFFFF2DB),
        onPrimaryContainer = Color(0xFF7A4700),
        navIndicator = Color(0xFFFFEBC9),
    )
    AppSettings.AccentColor.SAKURA_PINK -> if (dark) AccentPalette(
        primary = Color(0xFFFF7EB3),
        onPrimary = Color(0xFF4D0026),
        primaryContainer = Color(0xFF42182B),
        onPrimaryContainer = Color(0xFFFFCFE2),
        navIndicator = Color(0xFF4A1D32),
    ) else AccentPalette(
        primary = Color(0xFFC2185B),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFFCE4EC),
        onPrimaryContainer = Color(0xFF880E4F),
        navIndicator = Color(0xFFF8D6E3),
    )
    AppSettings.AccentColor.GRAPE_PURPLE -> if (dark) AccentPalette(
        primary = Color(0xFFB69CFF),
        onPrimary = Color(0xFF281061),
        primaryContainer = Color(0xFF2D204C),
        onPrimaryContainer = Color(0xFFE2D7FF),
        navIndicator = Color(0xFF342657),
    ) else AccentPalette(
        primary = Color(0xFF6A3FD1),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFEDE7FF),
        onPrimaryContainer = Color(0xFF45239B),
        navIndicator = Color(0xFFE5DCFF),
    )
}

private fun buildLspColors(
    style: AppSettings.UiStyle,
    dark: Boolean,
    m3: androidx.compose.material3.ColorScheme,
    accent: AppSettings.AccentColor = AppSettings.AccentColor.TACTICAL_GREEN,
): LspColors {
    val ap = accentPaletteFor(accent, dark, m3)
    return when (style) {
        AppSettings.UiStyle.MATERIAL_YOU -> LspColors(
            style = style,
            isDark = dark,
            background = if (dark) Color(0xFF111412) else Color(0xFFF6F8F7),
            surface = if (dark) Color(0xFF1B1F1D) else Color(0xFFFFFFFF),
            surfaceVariant = if (dark) Color(0xFF232926) else Color(0xFFEEF3F0),
            surfaceSubtle = if (dark) Color(0xFF2B322E) else Color(0xFFE6ECE8),
            outline = if (dark) Color(0xFF323A36) else Color(0xFFDDE4DF),
            divider = if (dark) Color(0xFF2A312D) else Color(0xFFE6EBE8),
            onSurface = m3.onSurface,
            onSurfaceVariant = m3.onSurfaceVariant,
            primary = ap.primary,
            onPrimary = ap.onPrimary,
            primaryContainer = ap.primaryContainer,
            onPrimaryContainer = ap.onPrimaryContainer,
            secondaryContainer = m3.secondaryContainer,
            onSecondaryContainer = m3.onSecondaryContainer,
            error = m3.error,
            errorContainer = m3.errorContainer,
            onErrorContainer = m3.onErrorContainer,
            warning = if (dark) Color(0xFFFBBF24) else Color(0xFFB45309),
            warningContainer = if (dark) Color(0xFF362A14) else Color(0xFFFEF3C7),
            onWarningContainer = if (dark) Color(0xFFFDE68A) else Color(0xFF78350F),
            cardRadius = 16.dp,
            navIndicator = ap.navIndicator,
        )

        AppSettings.UiStyle.HYPEROS -> LspColors(
            style = style,
            isDark = dark,
            background = if (dark) Color(0xFF000000) else Color(0xFFF6F6F6),
            surface = if (dark) Color(0xFF1C1C1E) else Color(0xFFFFFFFF),
            surfaceVariant = if (dark) Color(0xFF262629) else Color(0xFFF0F1F3),
            surfaceSubtle = if (dark) Color(0xFF2C2C2E) else Color(0xFFEAECEF),
            outline = Color.Transparent,
            divider = if (dark) Color(0xFF2C2C2E) else Color(0xFFECEEF0),
            onSurface = if (dark) Color(0xFFF2F2F7) else Color(0xFF111111),
            onSurfaceVariant = if (dark) Color(0xFF8E8E93) else Color(0xFF6E7177),
            primary = ap.primary,
            onPrimary = ap.onPrimary,
            primaryContainer = ap.primaryContainer,
            onPrimaryContainer = ap.onPrimaryContainer,
            secondaryContainer = if (dark) Color(0xFF262629) else Color(0xFFEDEFF2),
            onSecondaryContainer = if (dark) Color(0xFFE5E5EA) else Color(0xFF2C2E33),
            error = if (dark) Color(0xFFFF6961) else Color(0xFFD93025),
            errorContainer = if (dark) Color(0xFF3B1A1B) else Color(0xFFFDECEA),
            onErrorContainer = if (dark) Color(0xFFFFB4AB) else Color(0xFFA50E0E),
            warning = if (dark) Color(0xFFFFB340) else Color(0xFFB45309),
            warningContainer = if (dark) Color(0xFF332612) else Color(0xFFFEF3C7),
            onWarningContainer = if (dark) Color(0xFFFDE68A) else Color(0xFF78350F),
            cardRadius = 18.dp,
            navIndicator = ap.navIndicator,
        )
    }
}

@Composable
fun LspThemeProvider(
    style: AppSettings.UiStyle = AppSettings.UiStyle.MATERIAL_YOU,
    themeMode: AppSettings.ThemeMode = AppSettings.ThemeMode.SYSTEM,
    accentColor: AppSettings.AccentColor = AppSettings.AccentColor.TACTICAL_GREEN,
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) {
        AppSettings.ThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppSettings.ThemeMode.LIGHT -> false
        AppSettings.ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    val m3Scheme = when {
        accentColor == AppSettings.AccentColor.SYSTEM_WALLPAPER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        dark -> Md3GreenDark
        else -> Md3GreenLight
    }
    val lspColors = remember(style, dark, m3Scheme, accentColor) {
        buildLspColors(style, dark, m3Scheme, accentColor)
    }
    val themedM3 = remember(m3Scheme, lspColors) {
        m3Scheme.copy(
            primary = lspColors.primary,
            onPrimary = lspColors.onPrimary,
            primaryContainer = lspColors.primaryContainer,
            onPrimaryContainer = lspColors.onPrimaryContainer,
        )
    }
    MaterialTheme(colorScheme = themedM3) {
        CompositionLocalProvider(LocalLspColors provides lspColors, content = content)
    }
}

// ---------------------------------------------------------------- 基础卡片与布局容器

/**
 * 通用弹簧按压回弹修饰符：按下时微缩并带水波纹，松手弹簧回弹，消除生硬跳变。
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.lspPressBounce(
    enabled: Boolean = true,
    pressedScale: Float = 0.96f,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
): Modifier = composed {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled && onClick != null) pressedScale else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 650f),
        label = "lspBounceScale",
    )
    val clickMod = when {
        onClick != null && onLongClick != null -> Modifier.combinedClickable(
            interactionSource = interaction,
            indication = LocalIndication.current,
            enabled = enabled,
            onClick = onClick,
            onLongClick = onLongClick,
        )
        onClick != null -> Modifier.clickable(
            interactionSource = interaction,
            indication = LocalIndication.current,
            enabled = enabled,
            onClick = onClick,
        )
        else -> Modifier
    }
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .then(clickMod)
}

/** 纯平卡片：Material You 带极细描边，澎湃极简风纯白无描边；彻底去除假 3D 厚边 */
@Composable
fun LspCard(
    modifier: Modifier = Modifier,
    containerColor: Color = LspTheme.colors.surface,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LspTheme.colors
    val shape = RoundedCornerShape(c.cardRadius)
    val borderMod = if (c.outline != Color.Transparent) {
        Modifier.border(0.8.dp, c.outline, shape)
    } else {
        Modifier
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .lspPressBounce(enabled = true, pressedScale = 0.98f, onClick = onClick, onLongClick = onLongClick)
            .clip(shape)
            .background(containerColor, shape)
            .then(borderMod)
            .padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** 分组列表卡片（像 LSPosed / 澎湃设置页：无内边距，内部由 PreferenceRow 和细分割线拼成） */
@Composable
fun LspGroupCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    LspCard(
        modifier = modifier.padding(horizontal = 16.dp),
        contentPadding = PaddingValues(0.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

/** LSPosed 风格分组标题（清晰主色小字） */
@Composable
fun LspSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
) {
    val c = LspTheme.colors
    Text(
        text = title,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = c.primary,
        modifier = modifier.padding(start = 24.dp, end = 20.dp, top = 18.dp, bottom = 8.dp),
    )
}

/** 极细分割线 */
@Composable
fun LspDivider(
    modifier: Modifier = Modifier,
    indentStart: Dp = 0.dp,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = indentStart)
            .height(0.6.dp)
            .background(LspTheme.colors.divider),
    )
}

/** 顶部标准标题栏 */
@Composable
fun LspTopBar(
    title: String,
    subtitle: String = "",
    navigationIcon: ImageVector? = null,
    onNavigationClick: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    val c = LspTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (navigationIcon != null && onNavigationClick != null) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(c.surfaceVariant)
                    .clickable(onClick = onNavigationClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = navigationIcon,
                    contentDescription = "返回",
                    tint = c.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                fontSize = if (navigationIcon == null) 24.sp else 20.sp,
                fontWeight = FontWeight.Bold,
                color = c.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 12.sp,
                    color = c.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}

// ---------------------------------------------------------------- 设置行组件（对标 LSPosed Preference）

@Composable
fun LspPreferenceRow(
    title: String,
    summary: String = "",
    icon: ImageVector? = null,
    badge: String? = null,
    badgeColor: Color = LspTheme.colors.primaryContainer,
    badgeTextColor: Color = LspTheme.colors.onPrimaryContainer,
    enabled: Boolean = true,
    showChevron: Boolean = true,
    onClick: () -> Unit,
) {
    val c = LspTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .lspPressBounce(enabled = enabled, pressedScale = 0.985f, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = c.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
            if (summary.isNotBlank()) {
                Text(summary, fontSize = 12.sp, lineHeight = 16.sp, color = c.onSurfaceVariant)
            }
        }
        if (!badge.isNullOrBlank()) {
            LspBadge(text = badge, bg = badgeColor, fg = badgeTextColor)
        }
        if (showChevron) {
            Text("›", fontSize = 19.sp, color = c.onSurfaceVariant.copy(alpha = 0.65f))
        }
    }
}

@Composable
fun LspSwitchRow(
    title: String,
    summary: String = "",
    icon: ImageVector? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val c = LspTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .lspPressBounce(enabled = enabled, pressedScale = 0.985f, onClick = { onCheckedChange(!checked) })
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = c.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.onSurface)
            if (summary.isNotBlank()) {
                Text(summary, fontSize = 12.sp, lineHeight = 16.sp, color = c.onSurfaceVariant)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = if (enabled) onCheckedChange else null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = c.onPrimary,
                checkedTrackColor = c.primary,
                uncheckedThumbColor = c.onSurfaceVariant,
                uncheckedTrackColor = c.surfaceSubtle,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
fun LspInfoRow(
    label: String,
    value: String,
    valueColor: Color = LspTheme.colors.onSurfaceVariant,
) {
    val c = LspTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.onSurface, modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp, color = valueColor)
    }
}

// ---------------------------------------------------------------- 按钮、胶囊、标签、输入框

enum class LspButtonKind { PRIMARY, TONAL, OUTLINED, DANGER }

/** 纯平现代按钮（彻底无假 3D 厚边和阴影） */
@Composable
fun LspButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: LspButtonKind = LspButtonKind.PRIMARY,
    enabled: Boolean = true,
    height: Dp = 44.dp,
    fontSize: Int = 14,
) {
    val c = LspTheme.colors
    val shape = RoundedCornerShape(12.dp)
    val (bg, fg, border) = when (kind) {
        LspButtonKind.PRIMARY -> Triple(c.primary, c.onPrimary, Color.Transparent)
        LspButtonKind.TONAL -> Triple(c.primaryContainer, c.onPrimaryContainer, Color.Transparent)
        LspButtonKind.OUTLINED -> Triple(c.surfaceVariant, c.onSurface, c.outline)
        LspButtonKind.DANGER -> Triple(c.errorContainer, c.onErrorContainer, Color.Transparent)
    }
    Box(
        modifier = modifier
            .height(height)
            .alpha(if (enabled) 1f else 0.42f)
            .lspPressBounce(enabled = enabled, pressedScale = 0.96f, onClick = onClick)
            .clip(shape)
            .background(bg, shape)
            .then(if (border != Color.Transparent) Modifier.border(0.8.dp, border, shape) else Modifier)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = fontSize.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun LspBadge(
    text: String,
    modifier: Modifier = Modifier,
    bg: Color = LspTheme.colors.primaryContainer,
    fg: Color = LspTheme.colors.onPrimaryContainer,
    onClick: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = modifier
            .lspPressBounce(enabled = onClick != null, pressedScale = 0.94f, onClick = onClick)
            .clip(shape)
            .background(bg, shape)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1)
    }
}

@Composable
fun LspChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String = "",
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    val c = LspTheme.colors
    val shape = RoundedCornerShape(10.dp)
    val bg by animateColorAsState(
        targetValue = if (selected) c.primaryContainer else c.surfaceVariant,
        animationSpec = tween(200),
        label = "lspChipBg",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) c.onPrimaryContainer else c.onSurface,
        animationSpec = tween(200),
        label = "lspChipFg",
    )
    val border by animateColorAsState(
        targetValue = if (selected) c.primary.copy(alpha = 0.45f) else Color.Transparent,
        animationSpec = tween(200),
        label = "lspChipBorder",
    )
    Row(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.45f)
            .lspPressBounce(enabled = enabled, pressedScale = 0.95f, onClick = onClick, onLongClick = onLongClick)
            .clip(shape)
            .background(bg, shape)
            .border(1.dp, border, shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (leading != null) leading()
        Text(text = text, fontSize = 13.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, color = fg, maxLines = 1)
        if (subtitle.isNotBlank()) {
            Text(text = subtitle, fontSize = 11.sp, color = fg.copy(alpha = 0.72f), maxLines = 1)
        }
    }
}

@Composable
fun LspTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    placeholder: String = "",
    singleLine: Boolean = true,
    minLines: Int = 1,
    numeric: Boolean = false,
    monospace: Boolean = false,
) {
    val c = LspTheme.colors
    val shape = RoundedCornerShape(12.dp)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (label.isNotBlank()) {
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.onSurfaceVariant)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(c.surfaceVariant, shape)
                .then(if (c.outline != Color.Transparent) Modifier.border(0.8.dp, c.outline, shape) else Modifier)
                .padding(horizontal = 13.dp, vertical = 11.dp),
        ) {
            if (value.isEmpty() && placeholder.isNotBlank()) {
                Text(placeholder, fontSize = 13.sp, color = c.onSurfaceVariant.copy(alpha = 0.65f))
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = singleLine,
                minLines = minLines,
                keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
                textStyle = TextStyle(
                    fontSize = if (monospace) 12.sp else 14.sp,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                    color = c.onSurface,
                ),
                cursorBrush = SolidColor(c.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ---------------------------------------------------------------- 安全弹窗 & 统一二次确认弹窗

/** 原生 Dialog + 纯平卡片，绝不用 Miuix SuperDialog */
@Composable
fun LspDialog(
    onDismissRequest: () -> Unit,
    maxHeight: Dp = 640.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LspTheme.colors
    val shape = RoundedCornerShape(22.dp)
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val dialogScale by animateFloatAsState(
        targetValue = if (shown) 1f else 0.92f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 550f),
        label = "dialogScale",
    )
    val dialogAlpha by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(160),
        label = "dialogAlpha",
    )
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 28.dp)
                .graphicsLayer {
                    scaleX = dialogScale
                    scaleY = dialogScale
                    alpha = dialogAlpha
                },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .clip(shape)
                    .background(c.surface, shape)
                    .then(if (c.outline != Color.Transparent) Modifier.border(0.8.dp, c.outline, shape) else Modifier)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

/** 统一的高危操作二次确认弹窗（删日志、删规则、删样本、覆盖导入等全走这一套） */
@Composable
fun LspConfirmDialog(
    title: String,
    message: String,
    confirmText: String = "确认删除",
    cancelText: String = "取消",
    danger: Boolean = true,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LspTheme.colors
    LspDialog(onDismissRequest = onDismiss) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        Text(message, fontSize = 13.sp, lineHeight = 19.sp, color = c.onSurfaceVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LspButton(
                text = cancelText,
                kind = LspButtonKind.OUTLINED,
                modifier = Modifier.weight(1f),
                onClick = onDismiss,
            )
            LspButton(
                text = confirmText,
                kind = if (danger) LspButtonKind.DANGER else LspButtonKind.PRIMARY,
                modifier = Modifier.weight(1f),
                onClick = onConfirm,
            )
        }
    }
}

// ---------------------------------------------------------------- LSPosed 风格标准底部导航栏

data class LspNavItem(
    val label: String,
    val icon: ImageVector,
)

/**
 * 纯平 LSPosed / MD3 底部导航栏：
 * 无浮动外框、无假阴影，点击切换时胶囊指示器柔和渐变展开成主题主色。
 */
@Composable
fun LspBottomBar(
    items: List<LspNavItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LspTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(c.surface)
            .navigationBarsPadding(),
    ) {
        LspDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { idx, item ->
                val active = idx == selectedIndex
                val interaction = remember { MutableInteractionSource() }
                val progress by animateFloatAsState(
                    targetValue = if (active) 1f else 0f,
                    animationSpec = tween(320, easing = FastOutSlowInEasing),
                    label = "navProgress",
                )
                val pillWidth by animateDpAsState(
                    targetValue = if (active) 56.dp else 28.dp,
                    animationSpec = tween(280, easing = FastOutSlowInEasing),
                    label = "navPillW",
                )
                val iconTint by animateColorAsState(
                    targetValue = if (active) c.onPrimaryContainer else c.onSurfaceVariant,
                    animationSpec = tween(260),
                    label = "navIconTint",
                )
                val textTint by animateColorAsState(
                    targetValue = if (active) c.primary else c.onSurfaceVariant,
                    animationSpec = tween(260),
                    label = "navTextTint",
                )

                val tabPressed by interaction.collectIsPressedAsState()
                val tabScale by animateFloatAsState(
                    targetValue = if (tabPressed) 0.92f else 1f,
                    animationSpec = spring(dampingRatio = 0.65f, stiffness = 650f),
                    label = "tabBounce",
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .graphicsLayer {
                            scaleX = tabScale
                            scaleY = tabScale
                        }
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = { onSelect(idx) },
                        )
                        .padding(vertical = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .width(pillWidth)
                            .height(30.dp)
                            .clip(CircleShape)
                            .background(c.navIndicator.copy(alpha = progress)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.label,
                            tint = iconTint,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        text = item.label,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = textTint,
                    )
                }
            }
        }
    }
}

private tailrec fun Context.findLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.findLifecycleOwner()
    else -> null
}

/**
 * 响应式悬浮窗权限状态：每次从系统设置页返回（ON_RESUME）自动重新检查 `Settings.canDrawOverlays`，
 * 彻底杜绝「开完权限回来界面仍显示未授权、点开关又跳回系统设置」的陈旧状态 Bug。
 */
@Composable
fun rememberOverlayPermission(): Boolean {
    val context = LocalContext.current
    var granted by remember(context) { mutableStateOf(Settings.canDrawOverlays(context)) }
    val owner = remember(context) { context.findLifecycleOwner() }
    DisposableEffect(owner, context) {
        granted = Settings.canDrawOverlays(context)
        if (owner == null) {
            onDispose {}
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    granted = Settings.canDrawOverlays(context)
                }
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
    }
    return granted
}
