package com.patbaumgartner.android.stringtelephone.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Lab-only: surfaces the real OkHttp exception the app maps to SignInError.NETWORK.
 * The probe URL comes from an instrumentation argument and is never committed;
 * without it the test skips itself, so CI stays hermetic:
 * ```
 * adb shell am instrument -w -e probeUrl http://… \
 *   com.patbaumgartner.android.stringtelephone.test/…AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
class NetProbeTest {
    @Test
    fun probeCleartextGet() {
        val args = InstrumentationRegistry.getArguments()
        val url = args.getString("probeUrl")
        assumeTrue("probeUrl not provided; skipping", url != null)
        val mode = args.getString("bindMode") ?: "default" // default|wifi|vpn
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        var network: Network? = null
        if (mode != "default") {
            val transport = if (mode == "wifi") NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_VPN
            network = cm.allNetworks.firstOrNull { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(transport) == true
            }
            android.util.Log.e("NetProbe", "mode=$mode network=${network ?: "NONE-FOUND"}")
            if (network != null) cm.bindProcessToNetwork(network)
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        try {
            client.newCall(Request.Builder().url(url!!).build()).execute().use { r ->
                android.util.Log.e("NetProbe", "mode=$mode SUCCESS code=${r.code} body=${r.body?.string()?.take(60)}")
            }
        } catch (e: Throwable) {
            android.util.Log.e("NetProbe", "mode=$mode FAIL ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            if (network != null) cm.bindProcessToNetwork(null)
        }
    }
}
