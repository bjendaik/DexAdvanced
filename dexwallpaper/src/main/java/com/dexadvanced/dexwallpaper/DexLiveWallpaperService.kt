package com.dexadvanced.dexwallpaper

import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.service.wallpaper.WallpaperService
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder

/**
 * POC WallpaperService scaffold with android:supportsMultipleDisplays=true.
 * Uses hardware MediaPlayer -> Surface directly when visible on a secondary display.
 * Never activates automatically and refuses to replace the user's primary phone wallpaper.
 */
class DexLiveWallpaperService : WallpaperService() {
    override fun onCreateEngine(): Engine = DexVideoEngine()

    private inner class DexVideoEngine : Engine() {
        private var player: MediaPlayer? = null
        private var currentSurface: Surface? = null
        private var isEngineVisible: Boolean = false

        private fun targetDisplayId(): Int = runCatching {
            val method = Engine::class.java.getMethod("getDisplayContext")
            val dCtx = method.invoke(this) as? android.content.Context
            dCtx?.display?.displayId ?: Display.DEFAULT_DISPLAY
        }.getOrDefault(Display.DEFAULT_DISPLAY)

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            currentSurface = holder.surface
            startIfAllowed()
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            currentSurface = holder.surface
            applyFrameRateHint(holder.surface)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            isEngineVisible = visible
            if (visible) {
                startIfAllowed()
            } else {
                releasePlayer()
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            currentSurface = null
            releasePlayer()
        }

        override fun onDestroy() {
            releasePlayer()
            currentSurface = null
            super.onDestroy()
        }

        private fun startIfAllowed() {
            val displayId = targetDisplayId()
            if (!WallpaperLogic.shouldPlayOnDisplay(displayId, Display.DEFAULT_DISPLAY)) {
                // POC safety: never decode or draw onto the phone's default display.
                releasePlayer()
                return
            }
            val surface = currentSurface ?: return
            if (!surface.isValid || !isEngineVisible) return
            val settings = WallpaperPrefs.load(applicationContext)
            if (!settings.enabled || settings.videoUri.isNullOrBlank()) {
                releasePlayer()
                return
            }
            if (player != null) return

            applyFrameRateHint(surface)
            val uri = Uri.parse(settings.videoUri)
            runCatching {
                val mp = MediaPlayer().apply {
                    setSurface(surface)
                    isLooping = true
                    val vol = if (settings.muted) 0f else 1f
                    setVolume(vol, vol)
                    setOnPreparedListener { ready ->
                        if (isEngineVisible && currentSurface?.isValid == true) {
                            ready.start()
                        }
                    }
                    setOnErrorListener { _, _, _ ->
                        releasePlayer()
                        true
                    }
                    setDataSource(applicationContext, uri)
                    prepareAsync()
                }
                player = mp
            }.onFailure {
                releasePlayer()
            }
        }

        private fun applyFrameRateHint(surface: Surface) {
            val fps = WallpaperPrefs.load(applicationContext).fpsCap.fps.toFloat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && surface.isValid) {
                runCatching {
                    surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
                }
            }
        }

        private fun releasePlayer() {
            val existing = player ?: return
            player = null
            runCatching {
                existing.setSurface(null)
                existing.reset()
                existing.release()
            }
        }
    }
}
