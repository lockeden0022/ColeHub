package com.nuvio.app.features.servers.webdav

import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** One entry of a PROPFIND listing. [path] is the decoded absolute path on the server. */
internal data class WebDavEntry(
    val path: String,
    val isCollection: Boolean,
    val sizeBytes: Long?,
    val displayName: String?,
) {
    val name: String get() = displayName?.takeIf { it.isNotBlank() } ?: path.trimEnd('/').substringAfterLast('/')
}

/**
 * Minimal WebDAV transport over the app's raw HTTP bridge: PROPFIND listings and direct URLs.
 * The XML answers are parsed namespace-agnostic — servers prefix the DAV namespace differently.
 */
internal class WebDavClient(
    val rootUrl: String,
    username: String,
    password: String,
) {
    private val authorization: String = basicAuth(username, password)

    val rootPath: String = run {
        val schemeEnd = rootUrl.indexOf("://") + 3
        val pathStart = rootUrl.indexOf('/', schemeEnd).takeIf { it >= 0 } ?: rootUrl.length
        rootUrl.substring(pathStart).ifBlank { "/" }
    }

    fun authorizationHeader(): Map<String, String> = mapOf("Authorization" to authorization)

    /** Absolute URL for a server-relative decoded path (already starting with the dav root). */
    fun urlForPath(decodedPath: String): String {
        val schemeEnd = rootUrl.indexOf("://") + 3
        val hostEnd = rootUrl.indexOf('/', schemeEnd).takeIf { it >= 0 } ?: rootUrl.length
        val origin = rootUrl.substring(0, hostEnd)
        return origin + encodePath(decodedPath)
    }

    /** PROPFIND depth-0 — used to validate the credentials at sign-in. */
    suspend fun probe() {
        propfind(rootUrl, depth = 0)
    }

    /** Lists a share-relative collection path one level deep; "" lists the share root. */
    suspend fun list(relativePath: String): List<WebDavEntry> {
        val absolute = if (relativePath.isBlank()) {
            rootPath
        } else {
            rootPath.trimEnd('/') + "/" + relativePath
        }
        val body = propfind(urlForPath(absolute), depth = 1)
        val entries = parseMultistatus(body)
        val self = absolute.trimEnd('/') + "/"
        return entries.filter { entry ->
            val entryPath = entry.path.trimEnd('/') + "/"
            !entryPath.equals(self, ignoreCase = true)
        }
    }

    private suspend fun propfind(url: String, depth: Int): String {
        val response = try {
            httpRequestRaw(
                method = "PROPFIND",
                url = url,
                headers = mapOf(
                    "Authorization" to authorization,
                    "Depth" to depth.toString(),
                    "Content-Type" to "application/xml; charset=utf-8",
                ),
                body = PROPFIND_BODY,
            )
        } catch (error: Exception) {
            throw ServerException(ServerFailure.UNREACHABLE, error.message)
        }
        when (response.status) {
            in 200..299 -> return response.body
            401 -> throw ServerException(ServerFailure.AUTH_REQUIRED)
            403 -> throw ServerException(ServerFailure.FORBIDDEN)
            404 -> throw ServerException(ServerFailure.NOT_FOUND)
            else -> throw ServerException(ServerFailure.UNREACHABLE, "WebDAV answered ${response.status}")
        }
    }

    companion object {
        private const val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?><propfind xmlns="DAV:"><prop><displayname/><resourcetype/><getcontentlength/><getlastmodified/></prop></propfind>"""

        @OptIn(ExperimentalEncodingApi::class)
        fun basicAuth(username: String, password: String): String =
            "Basic " + Base64.encode("$username:$password".encodeToByteArray())

        /** Percent-encodes every path segment, keeping slashes. */
        fun encodePath(decodedPath: String): String = buildString(decodedPath.length + 16) {
            for (char in decodedPath) {
                when {
                    char == '/' -> append('/')
                    char.isLetterOrDigit() || char in "-_.~()" -> append(char)
                    char.code < 128 -> append('%').append(char.code.toString(16).uppercase().padStart(2, '0'))
                    else -> {
                        for (byte in char.toString().encodeToByteArray()) {
                            append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
                        }
                    }
                }
            }
        }

        fun decodePath(encoded: String): String {
            val out = StringBuilder(encoded.length)
            var index = 0
            val bytes = ArrayList<Byte>()
            fun flushBytes() {
                if (bytes.isNotEmpty()) {
                    out.append(bytes.toByteArray().decodeToString())
                    bytes.clear()
                }
            }
            while (index < encoded.length) {
                val char = encoded[index]
                if (char == '%' && index + 2 < encoded.length + 1 && index + 2 <= encoded.length - 1) {
                    val hex = encoded.substring(index + 1, (index + 3).coerceAtMost(encoded.length))
                    val value = hex.toIntOrNull(16)
                    if (value != null) {
                        bytes.add(value.toByte())
                        index += 3
                        continue
                    }
                }
                flushBytes()
                out.append(char)
                index += 1
            }
            flushBytes()
            return out.toString()
        }

        /** Namespace-agnostic parse of a multistatus body. */
        internal fun parseMultistatus(xml: String): List<WebDavEntry> {
            val entries = mutableListOf<WebDavEntry>()
            for (block in splitTopLevel(xml, "response")) {
                val href = tagValue(block, "href") ?: continue
                val collection = findTag(block, "resourcetype")?.let { innerTagPresent(it, "collection") } == true
                entries += WebDavEntry(
                    path = decodePath(href),
                    isCollection = collection,
                    sizeBytes = tagValue(block, "getcontentlength")?.trim()?.toLongOrNull(),
                    displayName = tagValue(block, "displayname")?.trim()?.takeIf { it.isNotBlank() },
                )
            }
            return entries
        }

        private fun splitTopLevel(xml: String, localName: String): List<String> {
            val open = Regex("<(?:[A-Za-z0-9]+:)?$localName(?:\\s[^>]*)?>")
            val close = Regex("</(?:[A-Za-z0-9]+:)?$localName\\s*>")
            val blocks = mutableListOf<String>()
            var position = 0
            while (true) {
                val start = open.find(xml, position) ?: break
                val end = close.find(xml, start.range.last + 1) ?: break
                blocks += xml.substring(start.range.first, end.range.last + 1)
                position = end.range.last + 1
            }
            return blocks
        }

        private fun findTag(xml: String, localName: String): String? {
            val match = Regex("<(?:[A-Za-z0-9]+:)?$localName(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9]+:)?$localName\\s*>", RegexOption.DOT_MATCHES_ALL)
                .find(xml)
            return match?.groupValues?.getOrNull(1)
        }

        private fun innerTagPresent(xml: String, localName: String): Boolean =
            Regex("<(?:[A-Za-z0-9]+:)?$localName(?:\\s[^>]*)?/?>").containsMatchIn(xml)

        private fun tagValue(xml: String, localName: String): String? = findTag(xml, localName)
    }
}
