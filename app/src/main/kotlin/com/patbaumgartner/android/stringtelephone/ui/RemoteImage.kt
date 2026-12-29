package com.patbaumgartner.android.stringtelephone.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.patbaumgartner.android.stringtelephone.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * One client for every [RemoteImage] fetch. A client per bubble multiplied
 * connection pools, threads and timeouts by the number of rendered images;
 * sharing it keeps one pool and lets OkHttp reuse keep-alive connections.
 */
private val remoteImageClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
}

/**
 * Small LRU of decoded bitmaps: scrolling a chat timeline re-composed the
 * same avatars and image bubbles many times; without a cache each
 * recomposition refetched and redecoded over the network.
 */
private val decodedCache = object : LruCache<String, Bitmap>(24) {}

/**
 * Bounds the first decode: sampling in powers of two keeps even a 50 MP
 * original under ~2K on the long edge (~12 MB of heap) instead of decoding
 * at full size and risking an OOM on low-memory devices.
 */
private const val MAX_DECODE_DIM = 2048

private fun sampleSizeFor(width: Int, height: Int): Int {
    var sample = 1
    while (max(width, height) / (sample * 2) >= MAX_DECODE_DIM) sample *= 2
    return sample
}

/**
 * Loads a (possibly authenticated) remote image into an [Image] composable
 * without pulling in a full image-loading library. Loading and failure remain
 * visible and accessible instead of leaving an empty tile.
 */
@Composable
fun RemoteImage(
    url: String,
    token: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    contentDescription: String? = null,
) {
    // Screenshot previews only: a pre-decoded bitmap rendered synchronously,
    // because Robolectric dispatches compose effects of later activities on a
    // stale looper, which would make the fetch non-deterministic. Null in
    // production, where the network path below always runs.
    RemoteImagePreview?.let { preset ->
        Image(bitmap = preset.asImageBitmap(), contentDescription = contentDescription, modifier = modifier, contentScale = contentScale)
        return
    }
    var bitmap by remember(url) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var loadFailed by remember(url, token) { mutableStateOf(false) }
    var reloadKey by remember(url, token) { mutableIntStateOf(0) }
    // Cache key includes the token: the media endpoint is auth-gated, and a
    // token change (re-login, revocation) must not serve the previous
    // session's decoded bytes for the same URL.
    val cacheKey = remember(url, token) { "$url\u0000${token.orEmpty()}" }
    LaunchedEffect(url, token, reloadKey) {
        if (url.isBlank()) return@LaunchedEffect
        // Re-decode from cache if available; network fetch + bounded decode otherwise.
        decodedCache.get(cacheKey)?.let { bitmap = it; loadFailed = false; return@LaunchedEffect }
        loadFailed = false
        bitmap = null
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url(url).apply {
                    token?.let { header("Authorization", "Bearer $it") }
                }.build()
                remoteImageClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@runCatching null
                    response.body?.bytes()?.let { bytes ->
                        // Bounded decode (Phase 21): a two-pass layout prevents
                        // 50-MP originals from OOMing mid-range Android devices.
                        // Pass 1 reads just dimensions; pass 2 decodes at bounded sample rate.
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight)
                        }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    }
                }
            }.getOrNull()
        }
        result?.let { decodedCache.put(cacheKey, it) }
        bitmap = result
        loadFailed = result == null
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(bitmap = bmp.asImageBitmap(), contentDescription = contentDescription, modifier = modifier, contentScale = contentScale)
    } else if (url.isNotBlank()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            if (loadFailed) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(12.dp),
                ) {
                    Icon(
                        StringTelephoneIcons.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        stringResource(R.string.image_load_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                    )
                    TextButton(onClick = { reloadKey++ }) {
                        Text(stringResource(R.string.retry), style = MaterialTheme.typography.labelMedium)
                    }
                }
            } else {
                val loading = stringResource(R.string.image_loading)
                CircularProgressIndicator(
                    modifier = Modifier.size(32.dp).semantics { this.contentDescription = loading },
                )
                Text(
                    loading,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}

/** Test-only seam: when set, [RemoteImage] renders this bitmap instead of fetching. */
internal var RemoteImagePreview: android.graphics.Bitmap? = null
