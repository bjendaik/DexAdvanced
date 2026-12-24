package com.dexadvanced.dexwallpaper

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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

/** Smooth crossfade preview for multi-image DeX slideshow mode. */
@Composable
fun ImageSlideshowPreview(
    imageUris: List<String>,
    scaleMode: WallpaperScaleMode,
    intervalSec: Int,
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

    var currentIndex by remember(imageUris) { mutableIntStateOf(0) }
    val safeIntervalMs = (WallpaperLogic.normalizeSlideInterval(intervalSec) * 1000L).coerceAtLeast(3000L)
    LaunchedEffect(imageUris, safeIntervalMs) {
        if (imageUris.size >= 2) {
            while (true) {
                delay(safeIntervalMs)
                currentIndex = (currentIndex + 1) % imageUris.size
            }
        }
    }

    val activeUri = imageUris[currentIndex.coerceIn(0, imageUris.lastIndex)]
    val contentScale = when (scaleMode) {
        WallpaperScaleMode.FIT -> ContentScale.Fit
        WallpaperScaleMode.FILL -> ContentScale.Crop
        WallpaperScaleMode.STRETCH -> ContentScale.FillBounds
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black),
    ) {
        Crossfade(
            targetState = activeUri,
            animationSpec = tween(durationMillis = 900),
            label = "dwp_slideshow_fade",
        ) { uriStr ->
            val context = LocalContext.current
            val bmp by produceState<Bitmap?>(initialValue = null, uriStr) {
                value = withContext(Dispatchers.IO) {
                    runCatching { SlideshowRenderer.decodeOrientedBitmap(context, Uri.parse(uriStr), 1024) }.getOrNull()
                }
            }
            val loaded = bmp
            if (loaded != null) {
                Image(
                    bitmap = loaded.asImageBitmap(),
                    contentDescription = null,
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize(),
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
                    text = "${currentIndex + 1}/${imageUris.size}",
                    color = Color.White,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
fun SelectedImagesStrip(
    imageUris: List<String>,
    enabled: Boolean,
    onRemove: (Int) -> Unit,
) {
    if (imageUris.isEmpty()) return
    val context = LocalContext.current
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(vertical = 2.dp),
    ) {
        itemsIndexed(imageUris, key = { index, uri -> "$index:$uri" }) { index, uriStr ->
            val thumb by produceState<Bitmap?>(initialValue = null, uriStr) {
                value = withContext(Dispatchers.IO) {
                    runCatching { SlideshowRenderer.decodeOrientedBitmap(context, Uri.parse(uriStr), 240) }.getOrNull()
                }
            }
            Box(
                modifier = Modifier
                    .width(72.dp)
                    .height(52.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                val bmp = thumb
                if (bmp != null) {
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
