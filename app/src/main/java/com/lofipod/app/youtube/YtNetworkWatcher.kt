package com.lofipod.app.youtube

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network

/**
 * Tells the YouTube resolver when the device's public address may have
 * changed. googlevideo URLs are signed over the requesting IP (`ip=` in
 * `sparams`), so a URL resolved on Wi-Fi 403s on mobile data — the cache
 * has to go the moment the default network changes, not after the first
 * failed request.
 *
 * `registerDefaultNetworkCallback` reports the CURRENT network right after
 * registering and then streams capability / link-property updates
 * (bandwidth, signal) for as long as that network stays up. Clearing on
 * "any callback" would empty the cache constantly, so this keeps the
 * current [Network] and fires [onChange] only for:
 *   - `onAvailable` of a DIFFERENT network than the one we know
 *     (the first report just records it);
 *   - `onLost` of the current network;
 *   - a change in the current network's address set (IPv6 privacy
 *     addresses rotate; the signed `ip` was the old one). The first
 *     address report per network only records it.
 *
 * [onChange] runs on ConnectivityManager's callback thread and must stay
 * cheap: the app passes a lambda that clears an already-constructed
 * resolver and does nothing otherwise — it must not force the OkHttp
 * client or the downloader into existence.
 */
class YtNetworkWatcher private constructor(private val onChange: (reason: String) -> Unit) :
    ConnectivityManager.NetworkCallback() {

    private val lock = Any()
    private var current: Network? = null
    private var addresses: Set<String>? = null

    override fun onAvailable(network: Network) {
        val changed = synchronized(lock) {
            val prev = current
            current = network
            if (prev != network) addresses = null
            prev != null && prev != network
        }
        if (changed) onChange("network_switch")
    }

    override fun onLost(network: Network) {
        val changed = synchronized(lock) {
            if (current == network) {
                current = null
                addresses = null
                true
            } else {
                false
            }
        }
        if (changed) onChange("network_lost")
    }

    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
        val now = linkProperties.linkAddresses.mapNotNull { it.address?.hostAddress }.toSet()
        val changed = synchronized(lock) {
            if (network != current) return@synchronized false
            val prev = addresses
            addresses = now
            prev != null && prev != now
        }
        if (changed) onChange("address_change")
    }

    companion object {
        /** Register once at app start. Failures (a ROM without the
         *  permission path, a test harness) are swallowed: the resolver's
         *  TTL and 403 re-resolve still bound staleness. */
        fun register(context: Context, onChange: (reason: String) -> Unit) {
            runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
                cm.registerDefaultNetworkCallback(YtNetworkWatcher(onChange))
            }
        }
    }
}
