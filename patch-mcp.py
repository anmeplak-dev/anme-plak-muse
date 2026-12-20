#!/usr/bin/env python3
"""MCP server for the agent app (ANME, 2026-12-20).

Adds a stateless MCP Streamable HTTP endpoint (POST /mcp, port 8766)
served by a plain ServerSocket + org.json, no new dependencies. A Bearer
token is always required: 32 random bytes as hex, generated once and kept
in getExternalFilesDir(null)/mcp-token.txt and filesDir/mcp-token.txt so
the owner can read it and hand it to an MCP client. Safe read-only tools plus a message channel for connected models
(channel_post/list/reply/replies): no files, memory, keys, shell, or deletion.
Usage: patch-mcp.py <nanomuse-full-root>
"""
import pathlib, sys

root = pathlib.Path(sys.argv[1])
main = root / 'android/src/android/app/src/main'
mcp_file = main / 'java/com/openminis/app/mcp/McpServer.kt'
minis_app = main / 'java/com/openminis/app/MinisApp.kt'

s = minis_app.read_text()
assert 'com.openminis.app.mcp.McpServer' not in s, 'MCP hook already present'
anchor = '        // Debug server: only start in debug builds (NEVER in release)'
assert s.count(anchor) == 1, 'Debug server anchor missing or ambiguous'

MCP_SERVER_KT = r'''package com.openminis.app.mcp

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Stateless MCP Streamable HTTP server (protocol 2025-06-18).
 *
 * POST /mcp on port 8766, one JSON-RPC 2.0 message per request, one JSON
 * response back (no sessions, no SSE stream, no batching). Plain
 * ServerSocket + org.json: no extra dependencies.
 *
 * A Bearer token is ALWAYS required, loopback included. The token is 32
 * random bytes as hex, generated once and stored in
 * getExternalFilesDir(null)/mcp-token.txt and filesDir/mcp-token.txt so
 * the owner can read it and give it to an MCP client. It is never logged.
 *
 * Safe read-only tools plus a message channel for connected models:
 * channel_post/list/reply/replies (text or image replies). No files,
 * memory, keys, shell, or deletion.
 */
class McpServer(private val context: Context) {

    companion object {
        private const val TAG = "McpServer"
        private const val PORT = 8766
        private const val PROTOCOL_VERSION = "2025-06-18"
        private const val SERVER_NAME = "anme-agent"
        private const val SERVER_VERSION = "0.44.0"
        private const val TOKEN_FILE = "mcp-token.txt"
        private const val MAX_BODY_BYTES = 1536 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val RATE_LIMIT_PER_MINUTE = 60
        private const val MAX_ECHO_CHARS = 10_000
        private const val MAX_IMAGE_B64 = 700_000
        private const val CHANNEL_FILE = "mcp-channel.json"
        private val TOOL_NAMES = listOf(
            "ping", "app_info", "capabilities_list", "device_status", "echo_text",
            "channel_post", "channel_list", "channel_reply", "channel_replies",
        )
    }

    @Volatile
    private var started = false
    private var serverSocket: ServerSocket? = null
    private lateinit var token: String

    // Per-IP request timestamps for the simple 60/minute rate limit.
    private val requestTimes = ConcurrentHashMap<String, ArrayDeque<Long>>()

    private class RpcException(val code: Int, message: String) : Exception(message)

    @Synchronized
    fun start() {
        if (started) return
        token = loadOrCreateToken()
        val socket = ServerSocket(PORT)
        socket.reuseAddress = true
        serverSocket = socket
        started = true
        Thread({ acceptLoop(socket) }, "mcp-server").apply { isDaemon = true }.start()
        Log.i(TAG, "MCP server listening on port $PORT (POST /mcp, Bearer token required)")
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (!socket.isClosed) Log.w(TAG, "accept failed: ${e.message}")
                continue
            }
            Thread({ handleClient(client) }, "mcp-client").apply { isDaemon = true }.start()
        }
    }


    // ------------------------------------------------------------ channel
    private val channelLock = Any()
    private fun loadChannel(): JSONObject = synchronized(channelLock) {
        val f = File(context.filesDir, CHANNEL_FILE)
        runCatching { JSONObject(f.readText()) }.getOrNull()
            ?.takeIf { it.has("messages") } ?: JSONObject().put("messages", JSONArray())
    }
    private fun saveChannel(channel: JSONObject) = synchronized(channelLock) {
        val f = File(context.filesDir, CHANNEL_FILE)
        val tmp = File(context.filesDir, "$CHANNEL_FILE.tmp")
        tmp.writeText(channel.toString())
        tmp.renameTo(f)
    }
    private fun publicReply(r: JSONObject): JSONObject = JSONObject()
        .put("id", r.optString("id")).put("sender", r.optString("sender"))
        .put("text", r.optString("text")).put("createdAt", r.optString("createdAt"))
        .put("hasImage", r.optString("imageBase64").isNotEmpty())
        .put("imageMimeType", r.optString("imageMimeType").ifEmpty { JSONObject.NULL })
    private fun publicMessage(m: JSONObject): JSONObject {
        val replies = JSONArray()
        val src = m.optJSONArray("replies") ?: JSONArray()
        for (i in 0 until src.length()) replies.put(publicReply(src.getJSONObject(i)))
        return JSONObject().put("id", m.optString("id")).put("sender", m.optString("sender"))
            .put("text", m.optString("text")).put("createdAt", m.optString("createdAt"))
            .put("replies", replies)
    }
    private fun findMessage(channel: JSONObject, id: String): JSONObject? {
        val messages = channel.optJSONArray("messages") ?: return null
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            if (m.optString("id") == id) return m
        }
        return null
    }

    // ---------------------------------------------------------------- token

    private fun tokenFiles(): List<File> {
        val files = mutableListOf<File>()
        runCatching { context.getExternalFilesDir(null) }.getOrNull()
            ?.let { files.add(File(it, TOKEN_FILE)) }
        files.add(File(context.filesDir, TOKEN_FILE))
        return files
    }

    private fun loadOrCreateToken(): String {
        val files = tokenFiles()
        val existing = files.firstNotNullOfOrNull { f ->
            runCatching { f.readText().trim() }.getOrNull()
                ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        }
        val value = existing ?: run {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            bytes.joinToString("") { "%02x".format(it) }
        }
        // Keep both copies in sync; either one alone is enough to recover.
        var written = 0
        for (f in files) {
            runCatching {
                f.parentFile?.mkdirs()
                if (!f.exists() || f.readText().trim() != value) f.writeText(value + "\n")
                written++
            }.onFailure { Log.w(TAG, "could not write token file ${f.name}: ${it.message}") }
        }
        if (written == 0) {
            Log.e(TAG, "token could not be saved anywhere; it will change on restart")
        }
        return value
    }

    /** Constant-time Bearer check; the token is mandatory for every request. */
    private fun isAuthorized(authorization: String?): Boolean {
        if (authorization == null) return false
        val parts = authorization.trim().split(Regex("\\s+"), limit = 2)
        if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return false
        return MessageDigest.isEqual(
            parts[1].trim().toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8),
        )
    }

    private fun rateLimitOk(ip: String): Boolean {
        val now = System.currentTimeMillis()
        val deque = requestTimes.getOrPut(ip) { ArrayDeque() }
        synchronized(deque) {
            while (deque.isNotEmpty() && now - deque.first() >= 60_000) deque.removeFirst()
            if (deque.size >= RATE_LIMIT_PER_MINUTE) return false
            deque.addLast(now)
            return true
        }
    }

    // ----------------------------------------------------------------- HTTP

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 10_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()

            val requestLine = readHeaderLine(input)
            if (requestLine.isNullOrBlank()) return
            val requestParts = requestLine.split(" ")
            if (requestParts.size < 2) {
                respond(output, 400, errorBody(null, -32600, "Invalid Request"))
                return
            }
            val method = requestParts[0].uppercase()
            val path = requestParts[1].substringBefore('?')

            val headers = HashMap<String, String>()
            var headerBytes = requestLine.length
            while (true) {
                val line = readHeaderLine(input) ?: break
                if (line.isEmpty()) break
                headerBytes += line.length
                if (headerBytes > MAX_HEADER_BYTES) {
                    respond(output, 431, errorBody(null, -32600, "Headers too large"))
                    return
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val ip = client.inetAddress?.hostAddress ?: "unknown"
            if (!rateLimitOk(ip)) {
                respond(output, 429, errorBody(null, -32000, "Rate limit exceeded"))
                return
            }
            if (!isAuthorized(headers["authorization"])) {
                respond(
                    output, 401, errorBody(null, -32001, "Unauthorized"),
                    extraHeaders = mapOf("WWW-Authenticate" to "Bearer"),
                )
                return
            }
            if (path != "/mcp") {
                respond(output, 404, errorBody(null, -32601, "Not found"))
                return
            }
            if (method != "POST") {
                // Stateless server: no SSE stream to open with GET.
                respond(
                    output, 405, errorBody(null, -32601, "Method not allowed"),
                    extraHeaders = mapOf("Allow" to "POST"),
                )
                return
            }
            if (headers.containsKey("transfer-encoding")) {
                respond(output, 400, errorBody(null, -32600, "Chunked bodies not supported"))
                return
            }
            val contentLength = headers["content-length"]?.toLongOrNull()
            if (contentLength == null || contentLength < 0) {
                respond(output, 411, errorBody(null, -32600, "Content-Length required"))
                return
            }
            if (contentLength > MAX_BODY_BYTES) {
                respond(output, 413, errorBody(null, -32600, "Request too large"))
                return
            }
            val body = readExactly(input, contentLength.toInt())
            if (body == null) {
                respond(output, 400, errorBody(null, -32700, "Parse error"))
                return
            }

            val (status, responseBody) = handleJsonRpc(String(body, Charsets.UTF_8))
            respond(output, status, responseBody)
        } catch (e: Exception) {
            Log.w(TAG, "client handling failed: ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun readHeaderLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8").trimEnd('\r')
            if (b == '\n'.code) return buf.toString("UTF-8").trimEnd('\r')
            buf.write(b)
            if (buf.size() > MAX_HEADER_BYTES) return buf.toString("UTF-8")
        }
    }

    private fun readExactly(input: BufferedInputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            if (read == -1) return null
            offset += read
        }
        return buf
    }

    private fun respond(
        output: OutputStream,
        status: Int,
        body: String?,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val reason = when (status) {
            200 -> "OK"; 202 -> "Accepted"; 400 -> "Bad Request"
            401 -> "Unauthorized"; 404 -> "Not Found"; 405 -> "Method Not Allowed"
            411 -> "Length Required"; 413 -> "Payload Too Large"
            429 -> "Too Many Requests"; 431 -> "Request Header Fields Too Large"
            else -> "Internal Server Error"
        }
        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val head = StringBuilder()
            .append("HTTP/1.1 $status $reason\r\n")
            .append("Content-Type: application/json\r\n")
            .append("Content-Length: ${bodyBytes.size}\r\n")
            .append("Connection: close\r\n")
        for ((k, v) in extraHeaders) head.append("$k: $v\r\n")
        head.append("\r\n")
        output.write(head.toString().toByteArray(Charsets.UTF_8))
        output.write(bodyBytes)
        output.flush()
    }

    // ------------------------------------------------------------- JSON-RPC

    private fun errorBody(id: Any?, code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()

    private fun resultBody(id: Any?, result: JSONObject): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("result", result)
            .toString()

    /** Returns HTTP status to response body (null body for 202). */
    private fun handleJsonRpc(text: String): Pair<Int, String?> {
        val request = try {
            JSONObject(text)
        } catch (e: Exception) {
            return 400 to errorBody(null, -32700, "Parse error")
        }
        val id: Any? = if (request.has("id") && !request.isNull("id")) request.get("id") else null
        val isNotification = !request.has("id")
        val method = request.optString("method", "")
        if (request.optString("jsonrpc") != "2.0" || method.isEmpty()) {
            return 400 to errorBody(id, -32600, "Invalid Request")
        }
        if (isNotification) {
            // notifications/initialized and any other notification: accept, no reply.
            return 202 to null
        }
        val params = request.optJSONObject("params") ?: JSONObject()
        return try {
            val result = when (method) {
                "initialize" -> initializeResult()
                "ping" -> JSONObject()
                "tools/list" -> JSONObject().put("tools", toolsList())
                "tools/call" -> callTool(params)
                else -> throw RpcException(-32601, "Method not found: $method")
            }
            200 to resultBody(id, result)
        } catch (e: RpcException) {
            200 to errorBody(id, e.code, e.message ?: "Error")
        } catch (e: Exception) {
            Log.w(TAG, "JSON-RPC $method failed: ${e.message}")
            200 to errorBody(id, -32603, "Internal error")
        }
    }

    private fun initializeResult(): JSONObject = JSONObject()
        .put("protocolVersion", PROTOCOL_VERSION)
        .put(
            "capabilities",
            JSONObject().put("tools", JSONObject().put("listChanged", false)),
        )
        .put(
            "serverInfo",
            JSONObject().put("name", SERVER_NAME).put("version", SERVER_VERSION),
        )

    // ---------------------------------------------------------------- tools

    private fun toolDef(name: String, description: String, properties: JSONObject, required: JSONArray): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "inputSchema",
                JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", required),
            )

    private fun toolsList(): JSONArray = JSONArray()
        .put(toolDef("ping", "Check the server is alive; returns pong.", JSONObject(), JSONArray()))
        .put(toolDef("app_info", "App package name and version. No device or account identifiers.", JSONObject(), JSONArray()))
        .put(toolDef("capabilities_list", "List what this MCP server offers and its limits.", JSONObject(), JSONArray()))
        .put(toolDef("device_status", "Battery level, free storage, and Android version. No device identifiers.", JSONObject(), JSONArray()))
        .put(
            toolDef(
                "echo_text",
                "Echo back the given text.",
                JSONObject().put(
                    "text",
                    JSONObject().put("type", "string").put("maxLength", MAX_ECHO_CHARS),
                ),
                JSONArray().put("text"),
            ),
        )
        .put(toolDef("channel_post", "Post a message to the connected-models channel; connected models see it with channel_list and reply with channel_reply.",
            JSONObject().put("sender", JSONObject().put("type", "string"))
                .put("text", JSONObject().put("type", "string").put("maxLength", MAX_ECHO_CHARS)),
            JSONArray().put("text")))
        .put(toolDef("channel_list", "List channel messages and replies for connected models.",
            JSONObject().put("limit", JSONObject().put("type", "integer")), JSONArray()))
        .put(toolDef("channel_reply", "Reply to a channel message with text and/or a base64 image.",
            JSONObject().put("messageId", JSONObject().put("type", "string"))
                .put("sender", JSONObject().put("type", "string"))
                .put("text", JSONObject().put("type", "string").put("maxLength", MAX_ECHO_CHARS))
                .put("imageBase64", JSONObject().put("type", "string").put("maxLength", MAX_IMAGE_B64))
                .put("imageMimeType", JSONObject().put("type", "string")),
            JSONArray().put("messageId")))
        .put(toolDef("channel_replies", "Read replies to a channel message; images return as MCP image content.",
            JSONObject().put("messageId", JSONObject().put("type", "string")),
            JSONArray().put("messageId")))

    private fun toolResult(structured: JSONObject, text: String): JSONObject = JSONObject()
        .put(
            "content",
            JSONArray().put(JSONObject().put("type", "text").put("text", text)),
        )
        .put("structuredContent", structured)
        .put("isError", false)

    private fun callTool(params: JSONObject): JSONObject {
        val name = params.optString("name", "")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val structured = when (name) {
            "ping" -> JSONObject().put("pong", true)
            "app_info" -> appInfo()
            "capabilities_list" -> capabilitiesList()
            "device_status" -> deviceStatus()
            "echo_text" -> {
                val text = args.opt("text") as? String
                    ?: throw RpcException(-32602, "echo_text requires a string 'text' argument")
                if (text.length > MAX_ECHO_CHARS) {
                    throw RpcException(-32602, "text is too long (max $MAX_ECHO_CHARS characters)")
                }
                return toolResult(JSONObject().put("text", text), text)
            }
            "channel_post" -> {
                val text = args.opt("text") as? String
                    ?: throw RpcException(-32602, "channel_post requires a string 'text' argument")
                if (text.isEmpty() || text.length > MAX_ECHO_CHARS) throw RpcException(-32602, "text is empty or too long")
                val channel = loadChannel()
                val msg = JSONObject().put("id", UUID.randomUUID().toString())
                    .put("sender", args.optString("sender", "model").take(80))
                    .put("text", text).put("createdAt", System.currentTimeMillis())
                    .put("replies", JSONArray())
                val messages = channel.optJSONArray("messages") ?: JSONArray()
                messages.put(msg)
                while (messages.length() > 200) messages.remove(0)
                channel.put("messages", messages)
                saveChannel(channel)
                val pub = publicMessage(msg)
                return toolResult(pub, pub.toString())
            }
            "channel_list" -> {
                val limit = args.optInt("limit", 20).coerceIn(1, 50)
                val src = loadChannel().optJSONArray("messages") ?: JSONArray()
                val out = JSONArray()
                for (i in maxOf(0, src.length() - limit) until src.length()) out.put(publicMessage(src.getJSONObject(i)))
                val structured = JSONObject().put("messages", out)
                return toolResult(structured, structured.toString())
            }
            "channel_reply" -> {
                val channel = loadChannel()
                val msg = findMessage(channel, args.optString("messageId"))
                    ?: throw RpcException(-32602, "message not found")
                val text = args.optString("text", "")
                val image = args.optString("imageBase64", "")
                if ((text.isEmpty() && image.isEmpty()) || text.length > MAX_ECHO_CHARS || image.length > MAX_IMAGE_B64) {
                    throw RpcException(-32602, "reply needs text or image within limits")
                }
                if (image.isNotEmpty() && !image.matches(Regex("[A-Za-z0-9+/=]+"))) throw RpcException(-32602, "image is not valid base64")
                val reply = JSONObject().put("id", UUID.randomUUID().toString())
                    .put("sender", args.optString("sender", "model").take(80))
                    .put("text", text).put("imageBase64", image)
                    .put("imageMimeType", args.optString("imageMimeType", "image/png").take(60))
                    .put("createdAt", System.currentTimeMillis())
                val replies = msg.optJSONArray("replies") ?: JSONArray()
                replies.put(reply)
                msg.put("replies", replies)
                saveChannel(channel)
                val pub = publicReply(reply)
                return toolResult(pub, pub.toString())
            }
            "channel_replies" -> {
                val msg = findMessage(loadChannel(), args.optString("messageId"))
                    ?: throw RpcException(-32602, "message not found")
                val src = msg.optJSONArray("replies") ?: JSONArray()
                val out = JSONArray()
                val content = JSONArray()
                for (i in 0 until src.length()) out.put(publicReply(src.getJSONObject(i)))
                val structured = JSONObject().put("messageId", msg.optString("id")).put("replies", out)
                content.put(JSONObject().put("type", "text").put("text", structured.toString()))
                for (i in 0 until src.length()) {
                    val r = src.getJSONObject(i)
                    val image = r.optString("imageBase64")
                    if (image.isNotEmpty()) content.put(JSONObject().put("type", "image")
                        .put("data", image).put("mimeType", r.optString("imageMimeType", "image/png")))
                }
                return JSONObject().put("content", content).put("structuredContent", structured).put("isError", false)
            }
            else -> throw RpcException(-32602, "Unknown tool: $name")
        }
        return toolResult(structured, structured.toString())
    }

    @Suppress("DEPRECATION") // pre-API-33/28 fallbacks below
    private fun appInfo(): JSONObject {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            pm.getPackageInfo(context.packageName, 0)
        }
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
        return JSONObject()
            .put("packageName", context.packageName)
            .put("versionName", info.versionName ?: "")
            .put("versionCode", versionCode)
            .put("serverName", SERVER_NAME)
            .put("serverVersion", SERVER_VERSION)
    }

    private fun capabilitiesList(): JSONObject = JSONObject()
        .put("protocolVersion", PROTOCOL_VERSION)
        .put("transport", "Streamable HTTP (stateless), POST /mcp")
        .put("port", PORT)
        .put("auth", "Bearer token always required")
        .put("rateLimitPerMinute", RATE_LIMIT_PER_MINUTE)
        .put("maxRequestBytes", MAX_BODY_BYTES)
        .put("tools", JSONArray(TOOL_NAMES))

    private fun deviceStatus(): JSONObject {
        val battery = context.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val stat = StatFs(Environment.getDataDirectory().path)
        return JSONObject()
            .put(
                "batteryPercent",
                if (level >= 0 && scale > 0) level * 100 / scale else JSONObject.NULL,
            )
            .put(
                "charging",
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL,
            )
            .put("storageTotalBytes", stat.totalBytes)
            .put("storageAvailableBytes", stat.availableBytes)
            .put("androidVersion", Build.VERSION.RELEASE ?: "")
            .put("androidSdk", Build.VERSION.SDK_INT)
    }
}
'''

# 1) the new McpServer.kt file
mcp_file.parent.mkdir(parents=True, exist_ok=True)
mcp_file.write_text(MCP_SERVER_KT)
print('McpServer.kt written:', mcp_file.relative_to(root))

# 2) launch hook in MinisApp.kt, next to the DebugServer block, always on
hook = '''        // MCP server (ANME): stateless Streamable HTTP on port 8766,
        // Bearer token always required, safe tools plus connected-models channel.
        // Always on (not debug-only); a failure here must never stop the app.
        try {
            com.openminis.app.mcp.McpServer(this).start()
        } catch (t: Throwable) {
            Log.w("MinisApp", "Failed to start MCP server: ${t.message}")
        }

'''
s = s.replace(anchor, hook + anchor, 1)
assert 'com.openminis.app.mcp.McpServer(this).start()' in s
minis_app.write_text(s)
print('MinisApp.kt: MCP launch hook added next to DebugServer')
print('MCP_PATCH_OK')
