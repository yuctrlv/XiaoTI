package com.xiaoti.auto.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

data class AppEntry(
    val label: String,
    val packageName: String,
    val icon: ImageBitmap? = null,
)

object AppCatalog {

    fun load(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == context.packageName) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            AppEntry(label = label, packageName = pkg)
        }.distinctBy { it.packageName }.sortedBy { it.label }
    }
}

/** 图标按包名缓存，首页/规则页/选择器共用，最多留 96 个。 */
private object AppIcons {
    private val cache = LruCache<String, ImageBitmap>(96)

    fun load(context: Context, packageName: String): ImageBitmap? {
        if (packageName.isBlank()) return null
        synchronized(cache) { cache.get(packageName) }?.let { return it }
        return runCatching {
            val drawable: Drawable = context.packageManager.getApplicationIcon(packageName)
            drawable.toBitmap(96, 96).asImageBitmap()
        }.getOrNull()?.also { bmp ->
            synchronized(cache) { cache.put(packageName, bmp) }
        }
    }
}

/**
 * 公共应用真实图标组件：优先异步显示手机上真实 App 图标，读不到时退回主题色首字徽章。
 */
@Composable
fun CozyAppIcon(
    packageName: String,
    label: String,
    modifier: Modifier = Modifier,
    size: Dp = 36.dp,
    initialIcon: ImageBitmap? = null,
) {
    val context = LocalContext.current
    val c = LspTheme.colors
    val bitmap by produceState<ImageBitmap?>(initialValue = initialIcon, packageName) {
        if (value == null && packageName.isNotBlank()) {
            value = withContext(Dispatchers.IO) { AppIcons.load(context, packageName) }
        }
    }
    val shape = RoundedCornerShape(size * 0.26f)
    if (bitmap != null) {
        Image(
            bitmap = bitmap!!,
            contentDescription = label,
            modifier = modifier
                .size(size)
                .clip(shape),
        )
    } else {
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(c.primaryContainer, shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label.take(1).uppercase().ifBlank { "?" },
                fontSize = (size.value * 0.42f).sp,
                fontWeight = FontWeight.Bold,
                color = c.onPrimaryContainer,
            )
        }
    }
}

@Composable
fun AppPickerDialog(
    apps: List<AppEntry>,
    onDismiss: () -> Unit,
    onPick: (AppEntry) -> Unit,
) {
    val c = LspTheme.colors
    var query by remember { mutableStateOf("") }
    val shown = remember(query, apps) {
        if (query.isBlank()) apps
        else apps.filter {
            it.label.contains(query, true) || it.packageName.contains(query, true)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 28.dp),
        ) {
            LspCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("选择目标应用", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
                        Text("共 ${apps.size} 个应用，支持按名称或包名搜索", fontSize = 11.sp, color = c.onSurfaceVariant)
                    }
                    TextButton("关闭", onClick = onDismiss)
                }

                LspTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索应用名，例如 QQ / 微信…",
                )

                if (shown.isEmpty()) {
                    Text("没有找到匹配的应用", fontSize = 12.sp, color = c.onSurfaceVariant)
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(shown, key = { it.packageName }) { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(c.surfaceVariant)
                                    .clickable { onPick(app) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CozyAppIcon(
                                    packageName = app.packageName,
                                    label = app.label,
                                    size = 36.dp,
                                    initialIcon = app.icon,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        app.label,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = c.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        app.packageName,
                                        fontSize = 11.sp,
                                        color = c.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text("›", fontSize = 18.sp, color = c.onSurfaceVariant.copy(alpha = 0.65f))
                            }
                        }
                    }
                }
            }
        }
    }
}
