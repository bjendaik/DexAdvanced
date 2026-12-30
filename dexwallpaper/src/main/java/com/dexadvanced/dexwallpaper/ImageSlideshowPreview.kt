package com.dexadvanced.dexwallpaper

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Pure JVM-testable helper for static image preview index normalization. */
internal object StaticImagePreviewPolicy {
    fun resolveDisplayIndex(imageCount: Int, selectedIndex: Int): Int {
        if (imageCount <= 0) return -1
        return selectedIndex.coerceIn(0, imageCount - 1)
    }

    fun cacheKey(uri: String, maxEdge: Int): String = "$maxEdge:$uri"
}

/**
 * Static image preview by default for multi-image DeX slideshow mode, with Hold-to-Preview
 * slideshow playback ONLY while pressing and holding left mouse button (DeX) or touching and holding.
 *
 * - Default: displays the first or user-selected image with zero timers or animations.
 * - While holding (when 2+ images are selected): advances according to [intervalSec].
 * - On release, pointer exit, cancel, focus loss, pause, or dispose: stops immediately and returns
 *   to the static selected image.
 * - Single image: stays static with no slideshow timer.
 */
@Composable
fun ImageSlideshowPreview(
    imageUris: List<String>,
    scaleMode: WallpaperScaleMode,
    selectedIndex: Int = 0,
    intervalSec: Int = 10,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (imageUris.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.dwp_images_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(16.dp),
            )
        }
        return
    }

    val safeSelectedIndex = StaticImagePreviewPolicy.resolveDisplayIndex(imageUris.size, selectedIndex)
    val environmentActive = rememberPreviewEnvironmentActive()
    var isHolding by remember(imageUris) { mutableStateOf(false) }

    LaunchedEffect(enabled, environmentActive, imageUris) {
        if (!enabled || !environmentActive || imageUris.size < 2) {
            isHolding = false
        }
    }
    DisposableEffect(imageUris) {
        onDispose { isHolding = false }
    }

    val activeSlideshow = HoldPreviewPolicy.shouldRunSlideshowWhileHolding(
        isHolding = isHolding && enabled && environmentActive,
        imageCount = imageUris.size,
    )

    var slideshowIndex by remember(imageUris, safeSelectedIndex) { mutableIntStateOf(safeSelectedIndex) }
    val safeIntervalMs = (WallpaperLogic.normalizeSlideInterval(intervalSec) * 1000L).coerceAtLeast(3_000L)

    LaunchedEffect(activeSlideshow, imageUris, safeIntervalMs, safeSelectedIndex) {
        if (!activeSlideshow) {
            slideshowIndex = safeSelectedIndex
            return@LaunchedEffect
        }
        slideshowIndex = safeSelectedIndex
        while (true) {
            delay(safeIntervalMs)
            slideshowIndex = HoldPreviewPolicy.nextSlideshowIndex(slideshowIndex, imageUris.size)
        }
    }

    val displayIndex = if (activeSlideshow) {
        StaticImagePreviewPolicy.resolveDisplayIndex(imageUris.size, slideshowIndex)
    } else {
        safeSelectedIndex
    }
    val activeUri = imageUris[displayIndex]
    val contentScale = StaticPreviewCache.scaleModeToContentScale(scaleMode)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black)
            .holdToPreviewGesture(
                key = imageUris,
                enabled = enabled && imageUris.size >= 2,
                hasMedia = imageUris.size >= 2,
                environmentActive = environmentActive,
                onHoldChanged = { holding -> isHolding = holding },
            ),
    ) {
        if (activeSlideshow) {
            Crossfade(
                targetState = activeUri,
                animationSpec = tween(durationMillis = 700),
                label = "dwp_hold_slideshow_fade",
            ) { uriStr ->
                CachedPreviewImage(uriStr = uriStr, contentScale = contentScale)
            }
        } else {
            CachedPreviewImage(uriStr = activeUri, contentScale = contentScale)
        }

        if (imageUris.size >= 2 && !activeSlideshow) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp),
                shape = RoundedCornerShape(6.dp),
                color = Color.Black.copy(alpha = 0.55f),
            ) {
                Text(
                    text = stringResource(R.string.z_dwp_hold_to_preview),
                    color = Color.White,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }

        if (imageUris.size >= 2) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
                shape = RoundedCornerShape(6.dp),
                color = Color.Black.copy(alpha = 0.55f),
            ) {
                Text(
                    text = "${displayIndex + 1}/${imageUris.size}",
                    color = Color.White,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun CachedPreviewImage(
    uriStr: String,
    contentScale: ContentScale,
) {
    val context = LocalContext.current
    val cacheKey = StaticImagePreviewPolicy.cacheKey(uriStr, 1024)
    val bmp by produceState<Bitmap?>(
        initialValue = StaticPreviewCache.getCachedImage(cacheKey),
        key1 = cacheKey,
    ) {
        val cached = StaticPreviewCache.getCachedImage(cacheKey)
        if (cached != null) {
            value = cached
        } else {
            val decoded = withContext(Dispatchers.IO) {
                runCatching { SlideshowRenderer.decodeOrientedBitmap(context, Uri.parse(uriStr), 1024) }.getOrNull()
            }
            if (decoded != null) {
                StaticPreviewCache.putCachedImage(cacheKey, decoded)
            }
            value = decoded
        }
    }
    val loaded = bmp
    if (loaded != null && !loaded.isRecycled) {
        Image(
            bitmap = loaded.asImageBitmap(),
            contentDescription = null,
            contentScale = contentScale,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
fun SelectedImagesStrip(
    imageUris: List<String>,
    enabled: Boolean,
    selectedIndex: Int = 0,
    onSelect: (Int) -> Unit = {},
    onRemove: (Int) -> Unit,
) {
    if (imageUris.isEmpty()) return
    val context = LocalContext.current
    val safeSelected = StaticImagePreviewPolicy.resolveDisplayIndex(imageUris.size, selectedIndex)
    val selectedBorderColor = MaterialTheme.colorScheme.primary
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(vertical = 2.dp),
    ) {
        itemsIndexed(imageUris, key = { index, uri -> "$index:$uri" }) { index, uriStr ->
            val thumbKey = StaticImagePreviewPolicy.cacheKey(uriStr, 240)
            val thumb by produceState<Bitmap?>(
                initialValue = StaticPreviewCache.getCachedImage(thumbKey),
                key1 = thumbKey,
            ) {
                val cached = StaticPreviewCache.getCachedImage(thumbKey)
                if (cached != null) {
                    value = cached
                } else {
                    val decoded = withContext(Dispatchers.IO) {
                        runCatching { SlideshowRenderer.decodeOrientedBitmap(context, Uri.parse(uriStr), 240) }.getOrNull()
                    }
                    if (decoded != null) {
                        StaticPreviewCache.putCachedImage(thumbKey, decoded)
                    }
                    value = decoded
                }
            }
            val isSelected = index == safeSelected
            Box(
                modifier = Modifier
                    .width(72.dp)
                    .height(52.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .then(
                        if (isSelected) {
                            Modifier.border(2.dp, selectedBorderColor, RoundedCornerShape(8.dp))
                        } else {
                            Modifier
                        },
                    )
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onSelect(index) },
            ) {
                val bmp = thumb
                if (bmp != null && !bmp.isRecycled) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(3.dp),
                    shape = RoundedCornerShape(4.dp),
                    color = Color.Black.copy(alpha = 0.6f),
                ) {
                    Text(
                        text = "${index + 1}",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
                if (enabled) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(3.dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.65f))
                            .clickable { onRemove(index) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "×",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }
}
