package com.zorvex.assistant.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Shared Android networking helper for ZORVEX.
 * - Detects true connectivity state via ConnectivityManager.
 * - Prefers IPv4 first on dual-stack mobile networks to avoid IPv6 stalls.
 * - Automatically falls back to DNS-over-HTTPS (8.8.8.8 / 1.1.1.1 / 8.8.4.4)
 *   if Android system/carrier DNS fails with UnknownHostException.
 */
object ZorvexNetworkHelper {

    private data class CachedDns(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long
    )

    private val dnsCache = ConcurrentHashMap<String, CachedDns>()

    // Direct IP-literal bootstrap client (never performs recursive hostname DNS lookups)
    private val dohClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(7, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val resilientDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // 1. Fast path: system DNS with IPv4 prioritized ahead of IPv6
            val systemAddrs = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
            if (!systemAddrs.isNullOrEmpty()) {
                val sorted = systemAddrs.sortedBy { if (it is Inet4Address) 0 else 1 }
                dnsCache[hostname] = CachedDns(sorted, System.currentTimeMillis() + CACHE_TTL_MS)
                return sorted
            }

            // 2. Fresh cached DoH/system addresses
            val now = System.currentTimeMillis()
            val cached = dnsCache[hostname]
            if (cached != null && now < cached.expiresAtMs && cached.addresses.isNotEmpty()) {
                return cached.addresses
            }

            // 3. Direct-IP DNS-over-HTTPS fallback (works even if carrier/ISP DNS fails)
            val dohResolved = resolveViaDoh(hostname)
            if (dohResolved.isNotEmpty()) {
                dnsCache[hostname] = CachedDns(dohResolved, now + CACHE_TTL_MS)
                return dohResolved
            }

            // 4. Stale cache fallback before failing
            if (cached != null && cached.addresses.isNotEmpty()) {
                return cached.addresses
            }

            throw UnknownHostException("Unable to resolve host \"$hostname\": No address associated with hostname")
        }
    }

    fun createRestClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .dns(resilientDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun createWebSocketClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .dns(resilientDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun hasNetworkConnection(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun describeNetworkFailure(context: Context, error: Throwable): String {
        if (!hasNetworkConnection(context)) {
            return "No internet connection detected. Please turn ON Mobile Data or Wi-Fi and try again."
        }
        return when (error) {
            is UnknownHostException ->
                "Could not reach Gemini servers (DNS lookup failed). Please check Mobile Data/Wi-Fi, VPN, or Private DNS settings and try again."
            is SocketTimeoutException ->
                "Connection to Google Gemini timed out. Please check your internet speed and try again."
            is SSLException ->
                "Secure HTTPS connection failed (${error.localizedMessage ?: "SSL error"}). Check device date/time or VPN settings."
            else ->
                "Network failure connecting to Gemini: ${error.localizedMessage ?: "Check internet connection"}"
        }
    }

    private fun resolveViaDoh(hostname: String): List<InetAddress> {
        val cleanHost = hostname.trim()
        if (cleanHost.isEmpty()) return emptyList()

        val endpoints = listOf(
            "https://8.8.8.8/resolve?name=$cleanHost&type=A",
            "https://1.1.1.1/dns-query?name=$cleanHost&type=A",
            "https://8.8.4.4/resolve?name=$cleanHost&type=A"
        )

        for (url in endpoints) {
            val resolved = querySingleDoh(url, cleanHost)
            if (resolved.isNotEmpty()) return resolved
        }
        return emptyList()
    }

    private fun querySingleDoh(url: String, hostname: String): List<InetAddress> {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .addHeader("Accept", "application/dns-json")
                .get()
                .build()
            dohClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                val answers = json.optJSONArray("Answer") ?: return@use emptyList()
                val list = mutableListOf<InetAddress>()
                for (i in 0 until answers.length()) {
                    val item = answers.optJSONObject(i) ?: continue
                    if (item.optInt("type", -1) != 1) continue
                    val ipText = item.optString("data").trim()
                    val ipBytes = parseIpv4Bytes(ipText) ?: continue
                    list.add(InetAddress.getByAddress(hostname, ipBytes))
                }
                list
            }
        }.getOrDefault(emptyList())
    }

    private fun parseIpv4Bytes(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return bytes
    }

    private const val CACHE_TTL_MS = 5 * 60 * 1000L
}
