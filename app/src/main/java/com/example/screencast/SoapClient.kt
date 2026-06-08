package com.example.screencast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale

class SoapClient(private val client: OkHttpClient) {

    suspend fun play(controlUrl: String, serviceType: String): Boolean {
        val bodyArgs = """
            <InstanceID>0</InstanceID>
            <Speed>1</Speed>
        """.trimIndent()
        DebugLogger.log("SoapClient", "Sending Play request to $controlUrl", DebugLogger.LogType.INFO)
        return executeAction(controlUrl, "Play", bodyArgs, serviceType)
    }

    suspend fun pause(controlUrl: String, serviceType: String): Boolean {
        val bodyArgs = """
            <InstanceID>0</InstanceID>
        """.trimIndent()
        DebugLogger.log("SoapClient", "Sending Pause request to $controlUrl", DebugLogger.LogType.INFO)
        return executeAction(controlUrl, "Pause", bodyArgs, serviceType)
    }

    suspend fun stop(controlUrl: String, serviceType: String): Boolean {
        val bodyArgs = """
            <InstanceID>0</InstanceID>
        """.trimIndent()
        DebugLogger.log("SoapClient", "Sending Stop request to $controlUrl", DebugLogger.LogType.INFO)
        return executeAction(controlUrl, "Stop", bodyArgs, serviceType)
    }

    suspend fun seek(controlUrl: String, timeSeconds: Long, serviceType: String): Boolean {
        val timeString = formatSecondsToSoapTime(timeSeconds)
        val bodyArgs = """
            <InstanceID>0</InstanceID>
            <Unit>REL_TIME</Unit>
            <Target>$timeString</Target>
        """.trimIndent()
        DebugLogger.log("SoapClient", "Sending Seek request to $controlUrl (Target: $timeString)", DebugLogger.LogType.INFO)
        return executeAction(controlUrl, "Seek", bodyArgs, serviceType)
    }

    private fun formatMsToDurationString(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    suspend fun setAVTransportUri(
        controlUrl: String,
        streamUrl: String,
        title: String,
        serviceType: String,
        subtitleUrl: String? = null,
        mimeType: String = "video/mp4",
        size: Long = 0L,
        durationMs: Long = 0L
    ): Boolean {
        DebugLogger.log(
            "SoapClient",
            "Configuring stream. URI: $streamUrl, Mime: $mimeType, Subtitles: ${subtitleUrl ?: "None"} Size: $size, DurationMs: $durationMs",
            DebugLogger.LogType.INFO
        )

        val finalDurationMs = if (durationMs > 0) durationMs else 7200000L // 2 hour fallback to guarantee seeking is enabled
        val durationStr = formatMsToDurationString(finalDurationMs)
        val sizeStr = if (size > 0) size.toString() else null

        val protocolStr = when (mimeType) {
            "video/x-motion-jpeg" -> {
                "http-get:*:video/x-motion-jpeg:DLNA.ORG_PN=MJPEG;DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            }
            else -> {
                "http-get:*:$mimeType:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            }
        }

        val resTag = buildString {
            append("<res protocolInfo=\"$protocolStr\"")
            if (sizeStr != null) {
                append(" size=\"$sizeStr\"")
            }
            append(" duration=\"$durationStr\"")
            append(">$streamUrl</res>")
        }

        val metadataStr = """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:sec="http://www.sec.co.kr/dlna">
                <item id="0" parentID="-1" restricted="false">
                    <dc:title>$title</dc:title>
                    <upnp:class>object.item.videoItem</upnp:class>
                    $resTag
                    ${if (subtitleUrl != null) """
                    <res protocolInfo="http-get:*:text/srt:*">$subtitleUrl</res>
                    <sec:CaptionInfoEx namespace="http://www.sec.co.kr/dlna">$subtitleUrl</sec:CaptionInfoEx>
                    <sec:CaptionInfo namespace="http://www.sec.co.kr/dlna">$subtitleUrl</sec:CaptionInfo>
                    <upnp:subTitleRaw>$subtitleUrl</upnp:subTitleRaw>
                    <upnp:subTitle>$subtitleUrl</upnp:subTitle>
                    """ else ""}
                </item>
            </DIDL-Lite>
        """.trimIndent()

        val escapedMetadata = metadataStr
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

        val bodyArgs = """
            <InstanceID>0</InstanceID>
            <CurrentURI>$streamUrl</CurrentURI>
            <CurrentURIMetaData>$escapedMetadata</CurrentURIMetaData>
        """.trimIndent()

        return executeAction(controlUrl, "SetAVTransportURI", bodyArgs, serviceType)
    }

    suspend fun getTransportState(controlUrl: String, serviceType: String): String? {
        val soapAction = "$serviceType#GetTransportInfo"
        val requestBody = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                <s:Body>
                    <u:GetTransportInfo xmlns:u="$serviceType">
                        <InstanceID>0</InstanceID>
                    </u:GetTransportInfo>
                </s:Body>
            </s:Envelope>
        """.trimIndent()

        val mediaType = "text/xml; charset=utf-8".toMediaType()
        val postBody = requestBody.toRequestBody(mediaType)

        val request = Request.Builder()
            .url(controlUrl)
            .post(postBody)
            .addHeader("SOAPACTION", "\"$soapAction\"")
            .addHeader("User-Agent", "DLNADOC/1.50 SEC_HHP_")
            .build()

        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val bodyText = response.body?.string() ?: ""
                        parseXmlTag(bodyText, "CurrentTransportState")
                    } else {
                        null
                    }
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    suspend fun getPositionInfo(controlUrl: String, serviceType: String): PositionInfo? {
        val soapAction = "$serviceType#GetPositionInfo"
        val requestBody = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                <s:Body>
                    <u:GetPositionInfo xmlns:u="$serviceType">
                        <InstanceID>0</InstanceID>
                    </u:GetPositionInfo>
                </s:Body>
            </s:Envelope>
        """.trimIndent()

        val mediaType = "text/xml; charset=utf-8".toMediaType()
        val postBody = requestBody.toRequestBody(mediaType)

        val request = Request.Builder()
            .url(controlUrl)
            .post(postBody)
            .addHeader("SOAPACTION", "\"$soapAction\"")
            .addHeader("User-Agent", "DLNADOC/1.50 SEC_HHP_")
            .build()

        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val bodyText = response.body?.string() ?: ""
                        val relTime = parseXmlTag(bodyText, "RelTime") ?: "00:00:00"
                        val duration = parseXmlTag(bodyText, "TrackDuration") ?: "00:00:00"
                        PositionInfo(
                            relTimeSeconds = parseTimeToSeconds(relTime),
                            durationSeconds = parseTimeToSeconds(duration)
                        )
                    } else {
                        null
                    }
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    private fun parseXmlTag(xml: String, tagName: String): String? {
        val pattern = "<$tagName>(.*?)</$tagName>".toRegex()
        return pattern.find(xml)?.groups?.get(1)?.value
    }

    private fun parseTimeToSeconds(timeStr: String): Long {
        val parts = timeStr.split(":")
        if (parts.size < 3) return 0L
        val h = parts[0].toLongOrNull() ?: 0L
        val m = parts[1].toLongOrNull() ?: 0L
        val s = parts[2].substringBefore(".").toLongOrNull() ?: 0L
        return h * 3600 + m * 60 + s
    }

    data class PositionInfo(val relTimeSeconds: Long, val durationSeconds: Long)

    private suspend fun executeAction(
        controlUrl: String,
        actionName: String,
        bodyArgs: String,
        serviceType: String
    ): Boolean {
        val soapAction = "$serviceType#$actionName"
        val requestBody = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                <s:Body>
                    <u:$actionName xmlns:u="$serviceType">
                        $bodyArgs
                    </u:$actionName>
                </s:Body>
            </s:Envelope>
        """.trimIndent()

        val mediaType = "text/xml; charset=utf-8".toMediaType()
        val postBody = requestBody.toRequestBody(mediaType)

        val request = Request.Builder()
            .url(controlUrl)
            .post(postBody)
            .addHeader("SOAPACTION", "\"$soapAction\"")
            .addHeader("User-Agent", "DLNADOC/1.50 SEC_HHP_") // Tells Samsung TV we are an authorized media controller
            .build()

        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    val isSuccess = response.isSuccessful
                    val code = response.code
                    if (isSuccess) {
                        DebugLogger.log("SoapClient", "SOAP $actionName success (Status $code)", DebugLogger.LogType.SUCCESS)
                    } else {
                        val bodyText = response.body?.string() ?: ""
                        DebugLogger.log(
                            "SoapClient",
                            "SOAP $actionName failed. Code $code, Payload: ${bodyText.take(150)}",
                            DebugLogger.LogType.ERROR
                        )
                    }
                    isSuccess
                }
            } catch (e: Exception) {
                DebugLogger.log("SoapClient", "SOAP action transport error: ${e.message}", DebugLogger.LogType.ERROR)
                false
            }
        }
    }

    private fun formatSecondsToSoapTime(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }
}
