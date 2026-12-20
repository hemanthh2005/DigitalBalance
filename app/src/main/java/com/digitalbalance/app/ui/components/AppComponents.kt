package com.digitalbalance.app.ui.components

import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.digitalbalance.app.ui.theme.StitchBorderColor
import com.digitalbalance.app.ui.theme.StitchCyanTeal
import com.digitalbalance.app.ui.theme.StitchInnerSurface
import com.digitalbalance.app.ui.theme.StitchLogoBlue
import com.digitalbalance.app.ui.theme.TextMutedSecondary
import com.digitalbalance.app.ui.theme.TextWhitePrimary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Bounded in-memory app icon cache so scrolling LazyColumn lists stays 60fps
 * without blocking the main thread with PackageManager binder calls.
 */
object AppIconCache {
    private const val MAX_ICONS = 140
    private val cache = LruCache<String, ImageBitmap>(MAX_ICONS)
    private val missing = Collections.synchronizedSet(HashSet<String>())

    fun get(packageName: String): ImageBitmap? = synchronized(cache) { cache.get(packageName) }

    fun put(packageName: String, bmp: ImageBitmap) {
        synchronized(cache) { cache.put(packageName, bmp) }
    }

    fun isKnownMissing(packageName: String): Boolean = missing.contains(packageName)

    fun markMissing(packageName: String) {
        missing.add(packageName)
    }
}

@Composable
fun AsyncAppIcon(
    packageName: String,
    appName: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val initialBitmap = AppIconCache.get(packageName)
    val bitmap by produceState<ImageBitmap?>(initialValue = initialBitmap, key1 = packageName) {
        if (value == null && !AppIconCache.isKnownMissing(packageName)) {
            val loaded = withContext(Dispatchers.IO) {
                try {
                    val drawable = context.packageManager.getApplicationIcon(packageName)
                    drawable.toBitmap(width = 88, height = 88).asImageBitmap()
                } catch (_: Exception) {
                    null
                }
            }
            if (loaded != null) {
                AppIconCache.put(packageName, loaded)
                value = loaded
            } else {
                AppIconCache.markMissing(packageName)
            }
        }
    }

    if (bitmap != null) {
        Image(
            bitmap = bitmap!!,
            contentDescription = appName,
            modifier = modifier
        )
    } else {
        Box(
            modifier = modifier
                .clip(RoundedCornerShape(10.dp))
                .background(StitchInnerSurface),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = appName.take(1).uppercase(),
                fontWeight = FontWeight.Bold,
                color = StitchCyanTeal
            )
        }
    }
}

@Composable
fun DigitalBalanceTopBar(
    title: String,
    subtitle: String? = null,
    showLogoBadge: Boolean = false,
    unreadNotificationsCount: Int = 0,
    isRefreshing: Boolean = false,
    onRefreshClick: (() -> Unit)? = null,
    onNotificationsClick: (() -> Unit)? = null,
    onProfileClick: () -> Unit,
    isSignedIn: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            if (showLogoBadge) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(StitchLogoBlue),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
            }
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                    fontWeight = FontWeight.Bold,
                    color = TextWhitePrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        color = StitchCyanTeal,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onRefreshClick != null) {
                IconButton(
                    onClick = onRefreshClick,
                    enabled = !isRefreshing
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = StitchCyanTeal,
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh",
                            tint = StitchCyanTeal,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            if (onNotificationsClick != null) {
                IconButton(onClick = onNotificationsClick) {
                    Box {
                        Icon(
                            imageVector = Icons.Default.NotificationsNone,
                            contentDescription = "Alerts",
                            tint = if (unreadNotificationsCount > 0) StitchCyanTeal else TextMutedSecondary,
                            modifier = Modifier.size(22.dp)
                        )
                        if (unreadNotificationsCount > 0) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .align(Alignment.TopEnd)
                                    .clip(CircleShape)
                                    .background(Color(0xFFEF4444))
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(4.dp))

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (isSignedIn) StitchCyanTeal.copy(alpha = 0.16f) else StitchInnerSurface)
                    .border(
                        width = 1.dp,
                        color = if (isSignedIn) StitchCyanTeal else StitchBorderColor,
                        shape = CircleShape
                    )
                    .semantics {
                        role = Role.Button
                        contentDescription = "Profile"
                    }
                    .clickable(onClick = onProfileClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Person,
                    contentDescription = null,
                    tint = if (isSignedIn) StitchCyanTeal else TextWhitePrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

fun formatDurationHuman(ms: Long): String {
    val totalMins = (ms / 60_000L).coerceAtLeast(0L)
    val h = totalMins / 60L
    val m = totalMins % 60L
    return when {
        h > 0 && m > 0 -> "${h}h ${m}m"
        h > 0 -> "${h}h"
        else -> "${m}m"
    }
}
