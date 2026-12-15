package dev.tsdroid.ui.component

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageResult
import coil.request.SuccessResult
import dev.tsdroid.background.CustomBackgroundManager
import dev.tsdroid.ui.theme.LocalReducedMotion
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

object AnimeWallpaperState {
    val currentUrl = mutableStateOf<String?>(null)
    val customBitmap = mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)

    /** 网络壁纸解码后的内存位图（磨砂烘焙等需要像素级访问的功能使用）。 */
    val wallpaperBitmap = mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)

    /** 当前实际绘制的壁纸（自定义图优先，其次网络壁纸），无则 null。 */
    val activeBitmap: androidx.compose.ui.graphics.ImageBitmap?
        get() = customBitmap.value ?: wallpaperBitmap.value

    /** 壁纸盒几何（磨砂面板换算偏移用），由铺壁纸的屏幕在布局时上报。 */
    var activeGeometry by mutableStateOf<WallpaperGeometry?>(null)

    val dominantColor = mutableStateOf<Color?>(null)
    private var customBackgroundLoaded = false
    private var onlineWallpaperFetched = false
    // No parent job to propagate to: an unexpected decode failure must be
    // logged, not crash the process via the default uncaught handler
    private val bgScope = CoroutineScope(
        Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            android.util.Log.w("AnimeWallpaperState", "Custom background decode failed", e)
        },
    )

    /**
     * Loads the wallpaper this session should show.
     *
     * [animeEnabled] is the user's "anime background" setting. When it is off
     * nothing is loaded and especially nothing is fetched: the app used to
     * request `loliapi.com` on every cold start regardless of the setting,
     * spending the user's traffic and leaking their IP to a third party for a
     * feature they never turned on.
     */
    suspend fun ensureFetched(context: Context, animeEnabled: Boolean) {
        WallpaperCacheManager.init(context)
        if (!animeEnabled) return
        if (!customBackgroundLoaded) {
            customBackgroundLoaded = true
            // Check existence synchronously: the decode below is async, so
            // customBitmap may still be null on the next line
            val hasCustom = CustomBackgroundManager.getActiveBackground(context) != null
            refreshCustomBackground(context)
            if (!hasCustom && !onlineWallpaperFetched) {
                onlineWallpaperFetched = true
                fetchOnlineWallpaper(context)
            }
        } else if (!onlineWallpaperFetched && CustomBackgroundManager.getActiveBackground(context) == null) {
            // Setting enabled later in the session: fetch now instead of
            // waiting for the next process start
            onlineWallpaperFetched = true
            fetchOnlineWallpaper(context)
        }
    }

    fun refreshCustomBackground(context: Context) {
        val customFile = CustomBackgroundManager.getActiveBackground(context)
        if (customFile == null) {
            customBitmap.value = null
            return
        }
        // A full-screen bitmap decode is too heavy for the caller's (main)
        // thread — decode off-main and downsample to about the display size
        bgScope.launch {
            val metrics = context.resources.displayMetrics
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(customFile.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= metrics.widthPixels &&
                bounds.outHeight / (sample * 2) >= metrics.heightPixels
            ) sample *= 2
            val bm = BitmapFactory.decodeFile(
                customFile.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return@launch
            customBitmap.value = bm.asImageBitmap()
            extractColorFromBitmap(bm)
        }
    }

    private suspend fun fetchOnlineWallpaper(context: Context) {
        withContext(Dispatchers.IO) {
            var networkSuccess = false
            try {
                val url = URL("https://www.loliapi.com/acg/pe/")
                val conn = url.openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val redirect = conn.getHeaderField("Location")
                val finalUrl = if (!redirect.isNullOrBlank()) redirect else conn.url.toString()
                conn.disconnect()
                currentUrl.value = finalUrl

                val imgConn = URL(finalUrl).openConnection() as HttpURLConnection
                imgConn.connectTimeout = 8000
                imgConn.readTimeout = 8000
                val bitmap = BitmapFactory.decodeStream(imgConn.inputStream)
                imgConn.disconnect()
                if (bitmap != null) {
                    extractColorFromBitmap(bitmap)
                    wallpaperBitmap.value = bitmap.asImageBitmap()
                    WallpaperCacheManager.saveToCache(context, finalUrl)
                    networkSuccess = true
                }
            } catch (_: Exception) {
            }
            if (!networkSuccess) {
                WallpaperCacheManager.getRandomCachedFile()?.let { cached ->
                    BitmapFactory.decodeFile(cached.absolutePath)?.let { bm ->
                        currentUrl.value = "file://${cached.absolutePath}"
                        wallpaperBitmap.value = bm.asImageBitmap()
                        extractColorFromBitmap(bm)
                    }
                }
            }
        }
    }

    private fun extractColorFromBitmap(bitmap: Bitmap) {
        val mutable = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return
        val scaled = Bitmap.createScaledBitmap(mutable, 48, 48, true)
        var r = 0; var g = 0; var b = 0; var count = 0
        for (x in 0 until scaled.width) {
            for (y in 0 until scaled.height) {
                val pixel = scaled.getPixel(x, y)
                if (android.graphics.Color.alpha(pixel) > 128) {
                    r += android.graphics.Color.red(pixel)
                    g += android.graphics.Color.green(pixel)
                    b += android.graphics.Color.blue(pixel)
                    count++
                }
            }
        }
        if (count > 0) {
            dominantColor.value = Color(
                red = (r.toFloat() / count / 255f).coerceIn(0f, 1f),
                green = (g.toFloat() / count / 255f).coerceIn(0f, 1f),
                blue = (b.toFloat() / count / 255f).coerceIn(0f, 1f),
            )
        }
    }

    fun extractDominantColor(result: ImageResult) {
        if (result !is SuccessResult) return
        val bitmap = when (val drawable = result.drawable) {
            is BitmapDrawable -> drawable.bitmap
            else -> return
        }
        extractColorFromBitmap(bitmap)
    }
}

@Composable
fun AnimeBackground(enabled: Boolean) {
    if (!enabled) return

    val context = LocalContext.current

    LaunchedEffect(Unit) {
        AnimeWallpaperState.ensureFetched(context, animeEnabled = true)
    }

    val customBmp = AnimeWallpaperState.customBitmap.value
    val url = AnimeWallpaperState.currentUrl.value

    var imageLoaded by remember { mutableStateOf(false) }
    val reducedMotion = LocalReducedMotion.current
    val imageAlpha by animateFloatAsState(
        targetValue = if (imageLoaded) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else tween(durationMillis = 600),
        label = "bgFadeIn",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .alpha(0.75f)
    ) {
        LaunchedEffect(customBmp) {
            if (customBmp != null) imageLoaded = true
        }

        if (customBmp != null) {
            androidx.compose.foundation.Image(
                bitmap = customBmp,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (url != null) {
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = imageAlpha },
                onSuccess = { state ->
                    imageLoaded = true
                    AnimeWallpaperState.extractDominantColor(state.result)
                },
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.08f),
                            Color.White.copy(alpha = 0.03f),
                            Color.White.copy(alpha = 0.08f),
                        )
                    )
                )
        )
    }
}
