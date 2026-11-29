// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.printer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends printer traffic over the local network the printer is on.
 *
 * A printer often sits on a Wi-Fi network with no internet (a travel router, or a printer's own
 * hotspot). Android then keeps mobile data as the default network, and a request to 192.168.x.x
 * would go out over mobile data and fail. Opening each connection on the Wi-Fi network directly
 * avoids that without changing the rest of the app's (or the device's) routing.
 */
class LocalNetwork(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    /** Wi-Fi first, then Ethernet (a USB adapter); null when neither is connected. */
    @Suppress("DEPRECATION")  // allNetworks: callbacks would be overkill for a lookup per request
    fun network(): Network? {
        val nets = cm.allNetworks.mapNotNull { n -> cm.getNetworkCapabilities(n)?.let { n to it } }
        return nets.firstOrNull { it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }?.first
            ?: nets.firstOrNull { it.second.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) }?.first
    }

    fun open(url: URL): HttpURLConnection {
        val n = network() ?: throw MoonrakerException(
            "This device isn't connected to Wi-Fi. Join the network your printer is on, then try again."
        )
        return n.openConnection(url) as HttpURLConnection
    }
}
