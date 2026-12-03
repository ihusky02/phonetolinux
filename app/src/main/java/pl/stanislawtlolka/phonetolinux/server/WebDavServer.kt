package pl.stanislawtlolka.phonetolinux.server

import android.os.Environment
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.FileInputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Embedded WebDAV server implementation handling file management operations
 * (OPTIONS, HEAD, PROPFIND, GET, PUT, MKCOL, DELETE).
 * Runs on top of NanoHTTPD alongside the main sockets service, with thread-safe date formatting,
 * XML/URI escaping, and path traversal protection for Linux file managers (Nautilus/Dolphin/Thunar).
 *
 * @author Stanisław Tlołka
 */
class WebDavServer(port: Int = 5001) : NanoHTTPD(port) {

    private val TAG = "WebDavServer"

    companion object {
        private val RFC1123_DATE_FORMAT = ThreadLocal.withInitial {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
        }

        fun escapeXml(value: String): String {
            return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")
        }

        fun encodeHrefPath(uriPath: String): String {
            val normalized = if (uriPath.startsWith("/")) uriPath else "/$uriPath"
            return normalized.split("/").joinToString("/") { segment ->
                if (segment.isEmpty()) "" else URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
            }
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val method = session.method
        val uri = session.uri

        Log.d(TAG, "Incoming WebDAV Request: Method=${method.name}, URI=$uri")

        return try {
            when (method) {
                Method.OPTIONS -> handleOptions()
                Method.HEAD -> handleHead(uri)
                Method.PROPFIND -> handlePropfind(uri)
                Method.GET -> handleGet(uri)
                Method.PUT -> handlePut(uri, session)
                Method.MKCOL -> handleMkcol(uri)
                Method.DELETE -> handleDelete(uri)
                else -> newFixedLengthResponse(
                    Response.Status.METHOD_NOT_ALLOWED,
                    MIME_PLAINTEXT,
                    "Method Not Allowed"
                )
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "Storage access denied by Android scoped storage for $uri: ${se.message}")
            newFixedLengthResponse(
                Response.Status.FORBIDDEN,
                MIME_PLAINTEXT,
                "Forbidden: ${se.message}"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Unhandled WebDAV server error processing $uri: ${e.message}", e)
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                MIME_PLAINTEXT,
                "Internal Server Error: ${e.message}"
            )
        }
    }

    private fun handleOptions(): Response {
        val response = newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, "")
        response.addHeader("DAV", "1, 2")
        response.addHeader("Allow", "GET, HEAD, PUT, OPTIONS, PROPFIND, MKCOL, DELETE")
        return response
    }

    private fun handleHead(uri: String): Response {
        val file = resolveStorageFile(uri)
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")
        if (!file.exists()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
        }
        val response = newFixedLengthResponse(Response.Status.OK, "application/octet-stream", "")
        if (!file.isDirectory) {
            response.addHeader("Content-Length", file.length().toString())
        }
        response.addHeader("Last-Modified", formatDate(file.lastModified()))
        return response
    }

    private fun handlePropfind(uri: String): Response {
        val targetFile = resolveStorageFile(uri)
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")

        if (!targetFile.exists()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File or directory not found")
        }

        val normalizedBaseUri = decodeUriPath(uri).ifEmpty { "/" }
        val xml = StringBuilder().apply {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
            append("<d:multistatus xmlns:d=\"DAV:\">\n")

            append(buildItemXml(normalizedBaseUri, targetFile))

            if (targetFile.isDirectory) {
                targetFile.listFiles()?.forEach { child ->
                    if (!child.name.startsWith(".")) {
                        val childUri = if (normalizedBaseUri.endsWith("/")) {
                            "$normalizedBaseUri${child.name}"
                        } else {
                            "$normalizedBaseUri/${child.name}"
                        }
                        append(buildItemXml(childUri, child))
                    }
                }
            }

            append("</d:multistatus>")
        }

        return newFixedLengthResponse(
            Response.Status.MULTI_STATUS,
            "application/xml; charset=utf-8",
            xml.toString()
        )
    }

    private fun buildItemXml(rawHref: String, file: File): String {
        val lastMod = formatDate(file.lastModified())
        val isDirectory = file.isDirectory
        val encodedHref = escapeXml(
            encodeHrefPath(rawHref).let { encoded ->
                if (isDirectory && !encoded.endsWith("/")) "$encoded/" else encoded
            }
        )
        val displayName = escapeXml(file.name.ifEmpty { "storage" })
        val resourceType = if (isDirectory) "<d:collection/>" else ""
        val contentLength = if (isDirectory) "" else "<d:getcontentlength>${file.length()}</d:getcontentlength>"

        return """
            <d:response>
                <d:href>$encodedHref</d:href>
                <d:propstat>
                    <d:prop>
                        <d:displayname>$displayName</d:displayname>
                        <d:resourcetype>$resourceType</d:resourcetype>
                        <d:getlastmodified>$lastMod</d:getlastmodified>
                        $contentLength
                    </d:prop>
                    <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
            </d:response>
        """.trimIndent() + "\n"
    }

    private fun handleGet(uri: String): Response {
        val file = resolveStorageFile(uri)
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")
        if (!file.exists() || file.isDirectory) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found")
        }

        return try {
            val fis = FileInputStream(file)
            newChunkedResponse(Response.Status.OK, "application/octet-stream", fis)
        } catch (se: SecurityException) {
            throw se
        } catch (e: Exception) {
            Log.e(TAG, "Error streaming file for download: ${e.message}", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error reading file")
        }
    }

    private fun handlePut(uri: String, session: IHTTPSession): Response {
        val destinationFile = resolveStorageFile(uri)
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")

        return try {
            val bodyFiles = HashMap<String, String>()
            session.parseBody(bodyFiles)

            val tempPath = bodyFiles["content"] ?: bodyFiles["postData"]
            if (tempPath != null) {
                val tempFile = File(tempPath)
                if (tempFile.exists()) {
                    destinationFile.parentFile?.mkdirs()
                    tempFile.copyTo(destinationFile, overwrite = true)
                    return newFixedLengthResponse(Response.Status.CREATED, MIME_PLAINTEXT, "File Uploaded Successfully")
                }
            }
            newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing file body payload")
        } catch (se: SecurityException) {
            throw se
        } catch (e: Exception) {
            Log.e(TAG, "Error writing uploaded file stream: ${e.message}", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error writing file")
        }
    }

    private fun handleMkcol(uri: String): Response {
        val dir = resolveStorageFile(uri)
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")
        if (dir.exists()) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Already exists")
        }
        return if (dir.mkdirs()) {
            newFixedLengthResponse(Response.Status.CREATED, MIME_PLAINTEXT, "Directory created")
        } else {
            newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Unable to create directory")
        }
    }

    private fun handleDelete(uri: String): Response {
        val target = resolveStorageFile(uri)
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")
        if (!target.exists()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
        val deleted = if (target.isDirectory) target.deleteRecursively() else target.delete()
        return if (deleted) {
            newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "")
        } else {
            newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Unable to delete resource")
        }
    }

    private fun formatDate(timestampMs: Long): String {
        return RFC1123_DATE_FORMAT.get()?.format(Date(timestampMs)) ?: ""
    }

    private fun decodeUriPath(uri: String): String {
        return try {
            URLDecoder.decode(uri.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            uri
        }
    }

    /**
     * Resolves incoming URL request URIs directly to Android external storage directory paths,
     * rejecting path traversal attempts outside external storage.
     */
    private fun resolveStorageFile(uri: String): File? {
        val decoded = decodeUriPath(uri)
        val cleanPath = decoded
            .removePrefix("/storage")
            .removePrefix("/dav")
            .trimStart('/')

        val rootDirectory = Environment.getExternalStorageDirectory()
        val resolved = if (cleanPath.isEmpty()) rootDirectory else File(rootDirectory, cleanPath)

        return try {
            val rootCanonical = rootDirectory.canonicalPath
            val targetCanonical = resolved.canonicalPath
            if (targetCanonical == rootCanonical || targetCanonical.startsWith("$rootCanonical${File.separator}")) {
                resolved
            } else {
                Log.w(TAG, "Blocked WebDAV path traversal attempt: $uri")
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed canonicalizing WebDAV path $uri: ${e.message}")
            null
        }
    }
}
