package com.dexadvanced.dexwallpaper

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.view.Surface
import android.view.TextureView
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Hardware-decoded inline video preview using TextureView + MediaPlayer.
 * Automatically releases decoder, Surface, and callbacks when disposed.
 */
@Composable
fun VideoWallpaperPreview(
    videoUri: String?,
    scaleMode: WallpaperScaleMode,
    fpsCap: WallpaperFpsCap,
    muted: Boolean,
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

    key(videoUri) {
        var videoW by remember { mutableIntStateOf(0) }
        var videoH by remember { mutableIntStateOf(0) }
        val holder = remember { PreviewPlayerHolder() }

        DisposableEffect(Unit) {
            onDispose { holder.release() }
        }

        Box(
            modifier = modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = true
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                holder.start(ctx, Uri.parse(videoUri), st, muted, fpsCap) { w, h ->
                                    videoW = w
                                    videoH = h
                                    applyMatrix(this@apply, w, h, scaleMode)
                                }
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                applyMatrix(this@apply, videoW, videoH, scaleMode)
                            }

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                holder.release()
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                update = { view ->
                    holder.setMuted(muted)
                    holder.setFpsCap(fpsCap)
                    applyMatrix(view, videoW, videoH, scaleMode)
                },
            )
        }
    }
}

private fun applyMatrix(view: TextureView, videoW: Int, videoH: Int, mode: WallpaperScaleMode) {
    val vw = view.width.toFloat()
    val vh = view.height.toFloat()
    val t = WallpaperLogic.computeTextureTransform(vw, vh, videoW.toFloat(), videoH.toFloat(), mode)
    val matrix = Matrix().apply {
        setScale(t.scaleX, t.scaleY)
        postTranslate(t.translateX, t.translateY)
    }
    view.setTransform(matrix)
}

private class PreviewPlayerHolder {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var currentUri: Uri? = null

    fun start(
        context: android.content.Context,
        uri: Uri,
        surfaceTexture: SurfaceTexture,
        muted: Boolean,
        fpsCap: WallpaperFpsCap,
        onVideoSize: (Int, Int) -> Unit,
    ) {
        release()
        currentUri = uri
        val targetSurface = Surface(surfaceTexture)
        surface = targetSurface
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && targetSurface.isValid) {
            runCatching {
                targetSurface.setFrameRate(fpsCap.fps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        }
        runCatching {
            player = MediaPlayer().apply {
                setSurface(targetSurface)
                isLooping = true
                val vol = if (muted) 0f else 1f
                setVolume(vol, vol)
                setOnVideoSizeChangedListener { _, w, h -> onVideoSize(w, h) }
                setOnPreparedListener { mp ->
                    if (currentUri == uri && surface?.isValid == true) {
                        mp.start()
                    }
                }
                setOnErrorListener { _, _, _ ->
                    release()
                    true
                }
                setDataSource(context.applicationContext, uri)
                prepareAsync()
            }
        }.onFailure { release() }
    }

    fun setMuted(muted: Boolean) {
        val vol = if (muted) 0f else 1f
        runCatching { player?.setVolume(vol, vol) }
    }

    fun setFpsCap(fpsCap: WallpaperFpsCap) {
        val s = surface ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && s.isValid) {
            runCatching {
                s.setFrameRate(fpsCap.fps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        }
    }

    fun release() {
        currentUri = null
        val p = player
        player = null
        val s = surface
        surface = null
        if (p != null) {
            runCatching {
                p.setSurface(null)
                p.reset()
                p.release()
            }
        }
        if (s != null) {
            runCatching { s.release() }
        }
    }
}
