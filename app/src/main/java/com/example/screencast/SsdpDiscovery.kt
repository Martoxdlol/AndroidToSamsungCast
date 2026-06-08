package com.example.screencast

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

class SsdpDiscovery(private val context: Context, private val okHttpClient: OkHttpClient) {

    suspend fun discoverDevices(): List<CastDevice> = withContext(Dispatchers.IO) {
        val discovered = mutableMapOf<String, CastDevice>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val multicastLock = wifi.createMulticastLock("swiftcast_multicast_lock")
        
        try {
            multicastLock.acquire()
            val socket = DatagramSocket()
            socket.soTimeout = 2000

            // Query SSDP discovery for all UPnP AVTransport devices (like Samsung and other TVs)
            val ssdpQuery = "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 3\r\n" +
                    "ST: urn:schemas-upnp-org:service:AVTransport:1\r\n\r\n"

            val group = InetAddress.getByName("239.255.255.250")
            val packet = DatagramPacket(ssdpQuery.toByteArray(), ssdpQuery.length, group, 1900)
            
            // Send twice for UDP packet redundancy
            socket.send(packet)
            socket.send(packet)

            val buffer = ByteArray(2048)
            val receivePacket = DatagramPacket(buffer, buffer.size)

            val startTime = System.currentTimeMillis()
            // Listen for 3 seconds for active TV responses
            while (System.currentTimeMillis() - startTime < 3000) {
                try {
                    socket.receive(receivePacket)
                    val response = String(receivePacket.data, 0, receivePacket.length)
                    val locationUrl = parseHeader(response, "LOCATION")
                    if (locationUrl != null && !discovered.containsKey(locationUrl)) {
                        val device = fetchDeviceDetails(locationUrl)
                        if (device != null) {
                            discovered[locationUrl] = device
                        }
                    }
                } catch (e: SocketTimeoutException) {
                    break
                } catch (e: Exception) {
                    Log.e("SsdpDiscovery", "SSDP receive packet error: ${e.message}")
                }
            }
            socket.close()
        } catch (e: Exception) {
            Log.e("SsdpDiscovery", "SSDP service discovery error: ${e.message}")
        } finally {
            if (multicastLock.isHeld) {
                multicastLock.release()
            }
        }
        
        discovered.values.toList()
    }

    private fun parseHeader(response: String, headerName: String): String? {
        val lines = response.split("\r\n")
        for (line in lines) {
            if (line.trim().startsWith(headerName, ignoreCase = true)) {
                return line.substringAfter(":").trim()
            }
        }
        return null
    }

    private fun fetchDeviceDetails(locationUrl: String): CastDevice? {
        try {
            val request = Request.Builder()
                .url(locationUrl)
                .addHeader("User-Agent", "DLNADOC/1.50 SEC_HHP_") // Tells Samsung TV we are an authorized media controller
                .build()

            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val xml = response.body?.string() ?: return null

                // Extract TV name
                var friendlyName = xml.substringAfter("<friendlyName>", "").substringBefore("</friendlyName>")
                if (friendlyName.isEmpty()) return null
                friendlyName = friendlyName
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&apos;", "'")

                // Search for AVTransport services
                val services = xml.split("<service>")
                var relativeControlUrl = ""
                var detectedServiceType = "urn:schemas-upnp-org:service:AVTransport:1"
                for (service in services) {
                    if (service.contains("urn:schemas-upnp-org:service:AVTransport:1")) {
                        relativeControlUrl = service.substringAfter("<controlURL>", "").substringBefore("</controlURL>").trim()
                        detectedServiceType = "urn:schemas-upnp-org:service:AVTransport:1"
                        break
                    } else if (service.contains("urn:schemas-upnp-org:service:AVTransport:2")) {
                        relativeControlUrl = service.substringAfter("<controlURL>", "").substringBefore("</controlURL>").trim()
                        detectedServiceType = "urn:schemas-upnp-org:service:AVTransport:2"
                        break
                    }
                }

                if (relativeControlUrl.isNotEmpty()) {
                    val controlUrl = resolveUrl(locationUrl, relativeControlUrl)
                    val ip = locationUrl.substringAfter("://").substringBefore(":").substringBefore("/")
                    return CastDevice(
                        name = friendlyName,
                        ipAddress = ip,
                        locationXmlUrl = locationUrl,
                        controlUrl = controlUrl,
                        serviceType = detectedServiceType
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("SsdpDiscovery", "Could not fetch details from $locationUrl: ${e.message}")
        }
        return null
    }

    private fun resolveUrl(baseUrl: String, relativeUrl: String): String {
        return if (relativeUrl.startsWith("http://") || relativeUrl.startsWith("https://")) {
            relativeUrl
        } else {
            try {
                val baseUri = java.net.URI(baseUrl)
                baseUri.resolve(relativeUrl).toString()
            } catch (e: Exception) {
                val base = baseUrl.substringBeforeLast("/")
                if (relativeUrl.startsWith("/")) {
                    val root = baseUrl.substringBefore("/", "http://") + "//" + java.net.URI(baseUrl).host
                    "$root$relativeUrl"
                } else {
                    "$base/$relativeUrl"
                }
            }
        }
    }
}
