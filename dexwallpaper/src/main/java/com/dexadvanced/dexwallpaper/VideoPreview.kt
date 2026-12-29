package com.dexadvanced.dexwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Video stream metadata extracted once off-UI-thread via MediaMetadataRetriever/MediaExtractor. */
data class VideoMediaMetadata(
    val codec: String = "unknown",
    val width: Int = 0,
    val height: Int = 0,
    val fps: String = "unknown",
    val bitrateBps: Long = 0L,
    val rotation: Int = 0,
    val durationMs: Long = 0L,
) {
    fun toCompactSummary(): String {
        val res = if (width > 0 && height > 0) "${width}x${height}" else "unknown"
        val bitrateStr = if (bitrateBps > 0L) "${bitrateBps / 1000L}kbps" else "unknown"
        return "codec=$codec,res=$res,fps=$fps,bitrate=$bitrateStr,rot=$rotation,durMs=$durationMs"
    }
}

/** Pure JVM-testable cache & telemetry holder for static previews (zero MediaPlayer/TextureView). */
object StaticPreviewCache {
    const val MAX_THUMBNAIL_EDGE = 960
    const val MAX_VIDEO_CACHE_ENTRIES = 4
    const val MAX_IMAGE_CACHE_ENTRIES = 12
    const val PREVIEW_MODE = "static_thumbnail"
    const val ACTIVE_PREVIEW_MEDIA_PLAYERS = 0

    internal data class CachedVideoPreview(
        val uri: String,
        val bitmap: Bitmap?,
        val metadata: VideoMediaMetadata,
        val status: String,
    )

    private fun <V> boundedLruMap(maxEntries: Int): LinkedHashMap<String, V> =
        object : LinkedHashMap<String, V>(maxEntries + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean =
                size > maxEntries
        }

    private val videoLock = Any()
    private val videoCache = boundedLruMap<CachedVideoPreview>(MAX_VIDEO_CACHE_ENTRIES)
    private val imageCache = boundedLruMap<Bitmap>(MAX_IMAGE_CACHE_ENTRIES)

    @Volatile
    var lastVideoMetadata: VideoMediaMetadata? = null
        private set

    @Volatile
    var lastVideoStatus: String = "idle"
        private set

    @Volatile
    var lastImageStatus: String = "idle"
        private set

    @Volatile
    var videoExtractCount: Int = 0
        private set

    @Volatile
    var videoCacheHitCount: Int = 0
        private set

    fun scaleModeToContentScale(scaleMode: WallpaperScaleMode): ContentScale = when (scaleMode) {
        WallpaperScaleMode.FIT -> ContentScale.Fit
        WallpaperScaleMode.FILL -> ContentScale.Crop
        WallpaperScaleMode.STRETCH -> ContentScale.FillBounds
    }

    /** Computes candidate frame timestamps (microseconds) for representative thumbnail extraction. */
    internal fun thumbnailTimeCandidatesUs(durationMs: Long): List<Long> {
        if (durationMs <= 0L) return listOf(1_000_000L, 0L, -1L)
        val durationUs = durationMs * 1000L
        val preferred = minOf(1_000_000L, durationUs / 4L).coerceAtLeast(0L)
        return listOf(preferred, 0L, -1L).distinct()
    }

    internal fun getCachedVideo(uri: String): CachedVideoPreview? = synchronized(videoLock) {
        val hit = videoCache[uri]
        if (hit != null && (hit.bitmap == null || !hit.bitmap.isRecycled)) {
            videoCacheHitCount++
            lastVideoMetadata = hit.metadata
            lastVideoStatus = "cache_hit(${hit.status})"
            hit
        } else {
            if (hit != null) videoCache.remove(uri)
            null
        }
    }

    internal fun putCachedVideo(entry: CachedVideoPreview) = synchronized(videoLock) {
        videoCache[entry.uri] = entry
        lastVideoMetadata = entry.metadata
        lastVideoStatus = entry.status
    }

    internal fun getCachedImage(key: String): Bitmap? = synchronized(videoLock) {
        val bmp = imageCache[key]
        if (bmp != null && !bmp.isRecycled) {
            lastImageStatus = "cache_hit"
            bmp
        } else {
            if (bmp != null) imageCache.remove(key)
            null
        }
    }

    internal fun putCachedImage(key: String, bitmap: Bitmap) = synchronized(videoLock) {
        imageCache[key] = bitmap
        lastImageStatus = "decoded"
    }

    fun clearAll() = synchronized(videoLock) {
        videoCache.clear()
        imageCache.clear()
        lastVideoMetadata = null
        lastVideoStatus = "cleared"
        lastImageStatus = "cleared"
    }

    fun diagnosticSummary(): String = synchronized(videoLock) {
        "mode=$PREVIEW_MODE,mediaPlayers=$ACTIVE_PREVIEW_MEDIA_PLAYERS," +
            "videoCache=${videoCache.size},imageCache=${imageCache.size}," +
            "extracts=$videoExtractCount,hits=$videoCacheHitCount," +
            "vidStatus=$lastVideoStatus,imgStatus=$lastImageStatus"
    }

    internal fun extractVideoPreviewAndMetadata(context: Context, uriString: String): CachedVideoPreview {
        getCachedVideo(uriString)?.let { return it }
        videoExtractCount++
        val app = context.applicationContext ?: context
        val uri = Uri.parse(uriString)
        val retriever = MediaMetadataRetriever()
        var bitmap: Bitmap? = null
        var metadata = VideoMediaMetadata()
        var status = "extracted"
        try {
            retriever.setDataSource(app, uri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()
            val captureFps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE).orEmpty()
            val frameCount = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0L

            val trackInfo = readVideoTrackInfo(app, uri)
            val resolvedCodec = trackInfo.first.ifBlank { mime.ifBlank { "unknown" } }
            val resolvedFps = when {
                trackInfo.second.isNotBlank() -> trackInfo.second
                captureFps.isNotBlank() -> captureFps
                frameCount > 0L && durationMs > 0L -> String.format(java.util.Locale.US, "%.1f", frameCount * 1000.0 / durationMs)
                else -> "unknown"
            }

            metadata = VideoMediaMetadata(
                codec = resolvedCodec,
                width = width,
                height = height,
                fps = resolvedFps,
                bitrateBps = bitrate,
                rotation = rotation,
                durationMs = durationMs,
            )

            for (timeUs in thumbnailTimeCandidatesUs(durationMs)) {
                bitmap = runCatching {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        MAX_THUMBNAIL_EDGE,
                        MAX_THUMBNAIL_EDGE,
                    )
                }.getOrNull()
                if (bitmap != null) break
            }
            if (bitmap == null) {
                for (timeUs in thumbnailTimeCandidatesUs(durationMs)) {
                    val raw = runCatching {
                        retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }.getOrNull()
                    if (raw != null) {
                        bitmap = downscaleBitmapIfNeeded(raw, MAX_THUMBNAIL_EDGE)
                        break
                    }
                }
            }
            if (bitmap == null) {
                status = "no_frame"
            }
        } catch (t: Throwable) {
            status = "err:${t.javaClass.simpleName}"
        } finally {
            runCatching { retriever.release() }
        }

        val entry = CachedVideoPreview(
            uri = uriString,
            bitmap = bitmap,
            metadata = metadata,
            status = status,
        )
        putCachedVideo(entry)
        return entry
    }

    private fun readVideoTrackInfo(context: Context, uri: Uri): Pair<String, String> {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/", ignoreCase = true)) {
                    val fps = runCatching {
                        if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toString()
                        } else {
                            ""
                        }
                    }.getOrDefault("")
                    return mime to fps
                }
            }
            "" to ""
        } catch (_: Throwable) {
            "" to ""
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun downscaleBitmapIfNeeded(src: Bitmap, maxEdge: Int): Bitmap {
        val maxDim = maxOf(src.width, src.height)
        if (maxDim <= maxEdge || maxDim <= 0) return src
        val ratio = maxEdge.toFloat() / maxDim.toFloat()
        val dstW = (src.width * ratio).toInt().coerceAtLeast(1)
        val dstH = (src.height * ratio).toInt().coerceAtLeast(1)
        return runCatching {
            val scaled = Bitmap.createScaledBitmap(src, dstW, dstH, true)
            if (scaled !== src) src.recycle()
            scaled
        }.getOrDefault(src)
    }
}

/**
 * Static thumbnail preview for video wallpaper selection across ALL One UI versions.
 *
 * Extracts a single representative frame off the UI thread via [MediaMetadataRetriever], caches it
 * per video URI, and releases the retriever immediately. Never creates a [android.media.MediaPlayer],
 * [android.view.TextureView], [android.view.Surface], or continuous hardware video decoder so
 * Samsung SystemUI remains the sole active video decoder for the DeX live wallpaper.
 */
@Composable
fun VideoWallpaperPreview(
    videoUri: String?,
    scaleMode: WallpaperScaleMode,
    modifier: Modifier = Modifier,
) {
    if (videoUri.isNullOrBlank()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.dwp_preview_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(16.dp),
            )
        }
        return
    }

    val context = LocalContext.current
    val preview by produceState<StaticPreviewCache.CachedVideoPreview?>(
        initialValue = StaticPreviewCache.getCachedVideo(videoUri),
        key1 = videoUri,
    ) {
        if (value == null || value?.uri != videoUri) {
            value = withContext(Dispatchers.IO) {
                StaticPreviewCache.extractVideoPreviewAndMetadata(context, videoUri)
            }
        }
    }

    val contentScale = StaticPreviewCache.scaleModeToContentScale(scaleMode)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = preview?.bitmap
        if (bmp != null && !bmp.isRecycled) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
