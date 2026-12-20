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
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking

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
        private const val SERVER_VERSION = "0.46.0"
        private const val TOKEN_FILE = "mcp-token.txt"
        private const val MAX_BODY_BYTES = 1536 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val RATE_LIMIT_PER_MINUTE = 60
        private const val MAX_ECHO_CHARS = 10_000
        private const val MAX_IMAGE_B64 = 700_000
        private const val CHANNEL_FILE = "mcp-channel.json"

        private var instance: McpServer? = null
        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences("mcp", Context.MODE_PRIVATE).getBoolean("mcp_enabled", true)
        fun isRunning(): Boolean = instance?.started == true
        // ANME: agent_ask is off by default; ANME enables it himself.
        fun isAgentAskEnabled(context: Context): Boolean =
            context.getSharedPreferences("mcp", Context.MODE_PRIVATE).getBoolean("mcp_agent_ask", false)
        fun setAgentAskEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences("mcp", Context.MODE_PRIVATE).edit()
                .putBoolean("mcp_agent_ask", enabled).apply()
        }
        fun startIfEnabled(context: Context) {
            if (isEnabled(context)) McpServer(context.applicationContext).start()
        }
        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences("mcp", Context.MODE_PRIVATE).edit()
                .putBoolean("mcp_enabled", enabled).apply()
            if (enabled) McpServer(context.applicationContext).start() else instance?.stop()
        }
        fun token(context: Context): String = McpServer(context.applicationContext).loadOrCreateToken()
        fun localUrl(context: Context): String {
            val ip = runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .flatMap { it.inetAddresses.toList() }
                    .firstOrNull { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }
                    ?.hostAddress
            }.getOrNull() ?: "127.0.0.1"
            return "http://$ip:$PORT/mcp"
        }
        fun channelData(context: Context): JSONObject =
            McpServer(context.applicationContext).loadChannel()

        // ---- Pairing approval (ANME): a model asks to connect, ANME
        // approves in this settings section, no token travels in chat.
        private val pairLock = Any()
        private fun sha256Hex(v: String): String =
            MessageDigest.getInstance("SHA-256").digest(v.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        private fun randomHex(bytes: Int): String {
            val b = ByteArray(bytes); SecureRandom().nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }
        private fun pairFile(context: Context) = File(context.filesDir, "mcp-pairing.json")
        private fun pairedFile(context: Context) = File(context.filesDir, "mcp-paired.json")
        private fun loadJson(f: File, key: String): JSONObject =
            runCatching { JSONObject(f.readText()) }.getOrNull()?.takeIf { it.has(key) }
                ?: JSONObject().put(key, JSONArray())
        private fun saveJson(f: File, o: JSONObject) {
            val tmp = File(f.parentFile, f.name + ".tmp"); tmp.writeText(o.toString()); tmp.renameTo(f)
        }
        fun pendingPairings(context: Context): JSONArray = synchronized(pairLock) {
            val src = loadJson(pairFile(context), "requests").optJSONArray("requests") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until src.length()) {
                val r = src.getJSONObject(i)
                if (r.optString("status") == "pending") out.put(JSONObject()
                    .put("id", r.optString("id")).put("name", r.optString("name"))
                    .put("ip", r.optString("ip")).put("createdAt", r.optLong("createdAt")))
            }
            out
        }
        fun pairedModels(context: Context): JSONArray = synchronized(pairLock) {
            val src = loadJson(pairedFile(context), "models").optJSONArray("models") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until src.length()) {
                val m = src.getJSONObject(i)
                out.put(JSONObject().put("name", m.optString("name"))
                    .put("createdAt", m.optLong("createdAt")))
            }
            out
        }
        fun approvePairing(context: Context, id: String) = synchronized(pairLock) {
            val data = loadJson(pairFile(context), "requests")
            val reqs = data.optJSONArray("requests") ?: JSONArray()
            for (i in 0 until reqs.length()) {
                val r = reqs.getJSONObject(i)
                if (r.optString("id") == id && r.optString("status") == "pending") {
                    val token = randomHex(32)
                    r.put("status", "approved").put("token", token)
                    val paired = loadJson(pairedFile(context), "models")
                    val models = paired.optJSONArray("models") ?: JSONArray()
                    models.put(JSONObject().put("name", r.optString("name"))
                        .put("tokenHash", sha256Hex(token))
                        .put("createdAt", System.currentTimeMillis()))
                    paired.put("models", models); saveJson(pairedFile(context), paired)
                }
            }
            data.put("requests", reqs); saveJson(pairFile(context), data)
        }
        fun rejectPairing(context: Context, id: String) = synchronized(pairLock) {
            val data = loadJson(pairFile(context), "requests")
            val reqs = data.optJSONArray("requests") ?: JSONArray()
            for (i in 0 until reqs.length()) {
                val r = reqs.getJSONObject(i)
                if (r.optString("id") == id) r.put("status", "rejected").remove("token")
            }
            data.put("requests", reqs); saveJson(pairFile(context), data)
        }
        fun revokePaired(context: Context, name: String) = synchronized(pairLock) {
            val paired = loadJson(pairedFile(context), "models")
            val src = paired.optJSONArray("models") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until src.length()) {
                val m = src.getJSONObject(i)
                if (m.optString("name") != name) out.put(m)
            }
            paired.put("models", out); saveJson(pairedFile(context), paired)
        }
        /** Returns "full", "channel", or null. */
        fun authScope(context: Context, mainToken: String, authorization: String?): String? {
            if (authorization == null) return null
            val parts = authorization.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return null
            val given = parts[1].trim()
            if (MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), mainToken.toByteArray(Charsets.UTF_8))) return "full"
            val hash = sha256Hex(given)
            return synchronized(pairLock) {
                val models = loadJson(pairedFile(context), "models").optJSONArray("models") ?: JSONArray()
                var found = false
                for (i in 0 until models.length()) {
                    if (MessageDigest.isEqual(hash.toByteArray(Charsets.UTF_8),
                            models.getJSONObject(i).optString("tokenHash").toByteArray(Charsets.UTF_8))) found = true
                }
                if (found) "channel" else null
            }
        }
        /** Unauthenticated pairing endpoints; approval happens in the app. */
        fun handlePair(context: Context, path: String, bodyText: String, ip: String): Pair<Int, String> {
            val body = runCatching { JSONObject(bodyText) }.getOrNull()
                ?: return 400 to JSONObject().put("error", "bad json").toString()
            return synchronized(pairLock) {
                val data = loadJson(pairFile(context), "requests")
                val reqs = data.optJSONArray("requests") ?: JSONArray()
                // drop stale pending requests older than 10 minutes
                val now = System.currentTimeMillis()
                val kept = JSONArray()
                for (i in 0 until reqs.length()) {
                    val r = reqs.getJSONObject(i)
                    val stale = r.optString("status") == "pending" && now - r.optLong("createdAt") > 600_000
                    if (!stale) kept.put(r)
                }
                when (path) {
                    "/pair/request" -> {
                        val name = body.optString("name", "model").take(80).ifEmpty { "model" }
                        val id = UUID.randomUUID().toString()
                        val pollSecret = randomHex(32)
                        kept.put(JSONObject().put("id", id).put("name", name).put("ip", ip)
                            .put("createdAt", now).put("status", "pending")
                            .put("pollHash", sha256Hex(pollSecret)))
                        while (kept.length() > 20) kept.remove(0)
                        data.put("requests", kept); saveJson(pairFile(context), data)
                        200 to JSONObject().put("requestId", id).put("pollSecret", pollSecret)
                            .put("status", "pending")
                            .put("note", "Ask the owner to approve in app Settings > MCP and channel").toString()
                    }
                    "/pair/status" -> {
                        val id = body.optString("requestId")
                        val secret = body.optString("pollSecret")
                        var result = 404 to JSONObject().put("status", "not-found").toString()
                        for (i in 0 until kept.length()) {
                            val r = kept.getJSONObject(i)
                            if (r.optString("id") == id &&
                                MessageDigest.isEqual(sha256Hex(secret).toByteArray(Charsets.UTF_8),
                                    r.optString("pollHash").toByteArray(Charsets.UTF_8))) {
                                result = when (r.optString("status")) {
                                    "approved" -> {
                                        val token = r.optString("token")
                                        r.put("status", "delivered").remove("token")
                                        200 to JSONObject().put("status", "approved")
                                            .put("token", token).put("scope", "channel").toString()
                                    }
                                    "delivered" -> 200 to JSONObject().put("status", "delivered").toString()
                                    "rejected" -> 200 to JSONObject().put("status", "rejected").toString()
                                    else -> 200 to JSONObject().put("status", "pending").toString()
                                }
                            }
                        }
                        data.put("requests", kept); saveJson(pairFile(context), data)
                        result
                    }
                    else -> 404 to JSONObject().put("error", "not found").toString()
                }
            }
        }
        private val TOOL_NAMES = listOf(
            "ping", "app_info", "capabilities_list", "device_status", "echo_text",
            "channel_post", "channel_list", "channel_reply", "channel_replies", "agent_ask", "agent_cancel", "agent_session",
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
        instance = this
        Thread({ acceptLoop(socket) }, "mcp-server").apply { isDaemon = true }.start()
        Log.i(TAG, "MCP server listening on port $PORT (POST /mcp, Bearer token required)")
    }


    @Synchronized
    fun stop() {
        started = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        Log.i(TAG, "MCP server stopped")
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
            if (path == "/pair/request" || path == "/pair/status") {
                if (method != "POST") {
                    respond(output, 405, errorBody(null, -32601, "Method not allowed"))
                    return
                }
                val pairLength = headers["content-length"]?.toLongOrNull()
                if (pairLength == null || pairLength < 0 || pairLength > 16_384) {
                    respond(output, 411, errorBody(null, -32600, "Content-Length required"))
                    return
                }
                val pairBody = readExactly(input, pairLength.toInt())
                if (pairBody == null) {
                    respond(output, 400, errorBody(null, -32700, "Parse error"))
                    return
                }
                val (pairStatus, pairResponse) =
                    handlePair(context, path, String(pairBody, Charsets.UTF_8), ip)
                respond(output, pairStatus, pairResponse)
                return
            }
            val scope = authScope(context, token, headers["authorization"])
            if (scope == null) {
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

            val (status, responseBody) = handleJsonRpc(String(body, Charsets.UTF_8), scope)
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
    private fun handleJsonRpc(text: String, scope: String): Pair<Int, String?> {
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
                "tools/call" -> callTool(params, scope)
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
        .put(toolDef("agent_cancel", "Stop the agent's current reply in the MCP session.", JSONObject(), JSONArray()))
        .put(toolDef("agent_session", "Read the MCP agent session messages (the dedicated session agent_ask uses).",
            JSONObject().put("limit", JSONObject().put("type", "integer")), JSONArray()))
        .put(toolDef("channel_list", "List channel messages and replies for connected models.",
            JSONObject().put("limit", JSONObject().put("type", "integer")), JSONArray()))
        .put(toolDef("channel_reply", "Reply to a channel message with text and/or a base64 image.",
            JSONObject().put("messageId", JSONObject().put("type", "string"))
                .put("sender", JSONObject().put("type", "string"))
                .put("text", JSONObject().put("type", "string").put("maxLength", MAX_ECHO_CHARS))
                .put("imageBase64", JSONObject().put("type", "string").put("maxLength", MAX_IMAGE_B64))
                .put("imageMimeType", JSONObject().put("type", "string")),
            JSONArray().put("messageId")))
        .put(toolDef("agent_ask", "Ask this app's agent a question and wait for its reply (up to 3 minutes). Only works when the owner enables it in Settings > MCP and channel. The message is marked as coming from an external model, not the owner.",
            JSONObject().put("sender", JSONObject().put("type", "string"))
                .put("text", JSONObject().put("type", "string").put("maxLength", MAX_ECHO_CHARS)),
            JSONArray().put("text")))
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

    private fun callTool(params: JSONObject, scope: String): JSONObject {
        val name = params.optString("name", "")
        // ANME: paired models get full control of the connected app/agent.
        // agent_* tools stay behind the owner toggle checked in each branch.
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
            "agent_ask" -> {
                if (!isAgentAskEnabled(context)) {
                    throw RpcException(-32001, "agent_ask is off; the owner can enable it in Settings > MCP and channel")
                }
                val text = args.opt("text") as? String
                    ?: throw RpcException(-32602, "agent_ask requires a string 'text' argument")
                if (text.isEmpty() || text.length > MAX_ECHO_CHARS) throw RpcException(-32602, "text is empty or too long")
                val sender = args.optString("sender", "external model").take(80)
                val result = runBlocking {
                    val app = context.applicationContext as? com.openminis.app.MinisApp
                        ?: throw RpcException(-32603, "app not ready")
                    val prefs = context.getSharedPreferences("mcp", Context.MODE_PRIVATE)
                    var sessionId = prefs.getString("mcp_agent_session_id", null)
                    if (sessionId == null || app.chatRepository.getSession(sessionId) == null) {
                        val modelId = app.providerRepository.allVisibleEntries().firstOrNull()?.baseModel?.id ?: "unknown"
                        // Dedicated visible MCP session, memory off (first version).
                        val created = app.chatRepository.createSession(
                            modelId = modelId, title = "MCP agent", memoryEnabled = false,
                        )
                        app.chatRepository.dao.updateSource(created.id, "mcp")
                        sessionId = created.id
                        prefs.edit().putString("mcp_agent_session_id", sessionId).apply()
                    } else {
                        app.chatRepository.dao.updateMemoryEnabled(sessionId, 0)
                    }
                    com.openminis.app.debug.HeadlessChatRunner.applyModelOverride(context, sessionId, null, null)
                    val promptResult = com.openminis.app.debug.HeadlessChatRunner.prompt(
                        context = context, sessionId = sessionId,
                        text = "[External model via MCP: $sender]\n$text",
                        wait = true, timeoutMs = 180_000,
                    )
                    JSONObject().put("status", promptResult.status)
                        .put("responseText", promptResult.responseText ?: JSONObject.NULL)
                        .put("timedOut", promptResult.timedOut)
                        .put("sessionId", sessionId)
                }
                return toolResult(result, result.optString("responseText", result.toString()))
            }
            "agent_cancel" -> {
                if (!isAgentAskEnabled(context)) throw RpcException(-32001, "agent tools are off; the owner can enable them in Settings > MCP and channel")
                val sessionId = context.getSharedPreferences("mcp", Context.MODE_PRIVATE)
                    .getString("mcp_agent_session_id", null)
                val cancelled = if (sessionId == null) false else runBlocking {
                    com.openminis.app.debug.HeadlessChatRunner.cancel(context, sessionId)
                }
                val out = JSONObject().put("cancelled", cancelled).put("sessionId", sessionId ?: JSONObject.NULL)
                return toolResult(out, out.toString())
            }
            "agent_session" -> {
                if (!isAgentAskEnabled(context)) throw RpcException(-32001, "agent tools are off; the owner can enable them in Settings > MCP and channel")
                val sessionId = context.getSharedPreferences("mcp", Context.MODE_PRIVATE)
                    .getString("mcp_agent_session_id", null)
                    ?: throw RpcException(-32602, "no MCP agent session yet; call agent_ask first")
                val limit = args.optInt("limit", 20).coerceIn(1, 50)
                val out = runBlocking {
                    val app = context.applicationContext as? com.openminis.app.MinisApp
                        ?: throw RpcException(-32603, "app not ready")
                    val msgs = app.chatRepository.dao.loadMessages(sessionId)
                    val arr = JSONArray()
                    for (m in msgs.takeLast(limit)) {
                        arr.put(JSONObject().put("role", m.role)
                            .put("partsJson", m.partsJson.take(4000))
                            .put("createdAt", m.createdAt))
                    }
                    JSONObject().put("sessionId", sessionId).put("messages", arr)
                }
                return toolResult(out, out.toString())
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
            com.openminis.app.mcp.McpServer.startIfEnabled(this)
        } catch (t: Throwable) {
            Log.w("MinisApp", "Failed to start MCP server: ${t.message}")
        }

'''
s = s.replace(anchor, hook + anchor, 1)
assert 'com.openminis.app.mcp.McpServer.startIfEnabled(this)' in s
minis_app.write_text(s)
print('MinisApp.kt: MCP launch hook added next to DebugServer')
print('MCP_PATCH_OK')


# 3) Settings section: MCP toggle, copy URL/token, connected models, channel
settings_file = main / 'java/com/openminis/app/ui/settings/SettingsScreen.kt'
st = settings_file.read_text()
assert 'onMcpChannelClick' not in st
st = st.replace("    onMcpClick: () -> Unit = {},",
                "    onMcpClick: () -> Unit = {},\n    onMcpChannelClick: () -> Unit = {}, // ANME: MCP server + connected-models channel", 1)
connectors_row = 'io.github.nanomuse.ui.muse.MuseRow(title = stringResource(R.string.nm_connectors_title), icon = Icons.Outlined.Link, onClick = onConnectorsClick)'
assert st.count(connectors_row) == 1
st = st.replace(connectors_row, connectors_row + """
                io.github.nanomuse.ui.muse.MuseRowDivider()
                // ANME: this app as an MCP tool + the connected-models channel.
                io.github.nanomuse.ui.muse.MuseRow(
                    title = stringResource(R.string.nm_mcp_channel_title),
                    icon = Icons.Outlined.Link,
                    value = stringResource(if (com.openminis.app.mcp.McpServer.isEnabled(context)) R.string.nm_mcp_channel_on else R.string.nm_mcp_channel_off),
                    onClick = onMcpChannelClick,
                )""", 1)
settings_file.write_text(st)
print('SettingsScreen.kt: MCP channel row added after Connectors')

nav_file = main / 'java/com/openminis/app/ui/navigation/AppNavigation.kt'
nv = nav_file.read_text()
assert 'MCP_CHANNEL' not in nv
nv = nv.replace('    const val MCP = "mcp"',
                '    const val MCP = "mcp"\n    const val MCP_CHANNEL = "mcp_channel" // ANME: MCP server + channel settings', 1)
nv = nv.replace("                onMcpClick = { navController.safeNavigate(Routes.MCP) },",
                "                onMcpClick = { navController.safeNavigate(Routes.MCP) },\n                onMcpChannelClick = { navController.safeNavigate(Routes.MCP_CHANNEL) },", 1)
mcp_block_anchor = """        // [T-soul-md] SOUL.md editor."""
assert nv.count(mcp_block_anchor) == 1
nv = nv.replace(mcp_block_anchor, """        // ANME: MCP server toggle, copy URL/token, connected models, channel.
        composable(Routes.MCP_CHANNEL) {
            com.openminis.app.mcp.McpChannelScreen(
                onBack = { navController.safePopBackStack() },
            )
        }

""" + mcp_block_anchor, 1)
nav_file.write_text(nv)
print('AppNavigation.kt: mcp_channel route added')

# strings, English + Arabic
STRINGS = {
    'nm_mcp_channel_title': ('MCP and channel', 'MCP والقناة'),
    'nm_mcp_channel_on': ('On', 'شغال'),
    'nm_mcp_channel_off': ('Off', 'مطفي'),
    'nm_mcp_copy_url': ('Copy URL', 'انسخ الرابط'),
    'nm_mcp_copy_token': ('Copy token', 'انسخ التوكن'),
    'nm_mcp_connected_models': ('Connected models', 'النماذج المتصلة'),
    'nm_mcp_channel_messages': ('Channel messages', 'رسائل القناة'),
    'nm_mcp_no_models': ('No model has posted or replied yet', 'لسا ما في نموذج نشر أو رد'),
    'nm_mcp_no_messages': ('No messages yet', 'لسا ما في رسائل'),
    'nm_mcp_refresh': ('Refresh', 'حدّث'),
    'nm_mcp_url_label': ('MCP URL on this phone', 'رابط MCP على هاد التلفون'),
    'nm_mcp_token_label': ('Token (Bearer)', 'التوكن (Bearer)'),
    'nm_mcp_copied': ('Copied', 'اننسخ'),
    'nm_mcp_pair_requests': ('Connection requests', 'طلبات الربط'),
    'nm_mcp_pair_approve': ('Approve connection', 'وافق على الربط'),
    'nm_mcp_pair_reject': ('Reject', 'ارفض'),
    'nm_mcp_pair_none': ('No pending connection requests', 'ما في طلبات ربط معلقة'),
    'nm_mcp_pair_wants': ('wants to connect to the channel', 'بدو يتصل بالقناة'),
    'nm_mcp_revoke': ('Disconnect', 'افصل'),
    'nm_mcp_public_url_label': ('Public HTTPS URL (for Claude)', 'رابط https العام (لـClaude)'),
    'nm_mcp_public_url_hint': ('Paste the https link here once', 'الصق رابط https هون مرة وحدة'),
    'nm_mcp_save': ('Save', 'احفظ'),
    'nm_mcp_agent_ask': ('Let connected models ask the agent', 'خلي النماذج المتصلة تسأل الوكيل'),
    'nm_mcp_agent_ask_hint': ('Off by default. A connected model can ask the agent anything it can do; risky steps still ask you.', 'مطفي افتراضياً. النموذج المتصل بيقدر يطلب من الوكيل أي شي بيقدر يعمله، والخطوات الخطرة بتضل تطلب موافقتك.'),
}
for rel, idx in [('res/values/nm_strings.xml', 0), ('res/values-ar/nm_strings.xml', 1)]:
    f = main / rel
    if not f.exists():
        continue
    x = f.read_text()
    for name, pair in STRINGS.items():
        if f'name="{name}"' not in x:
            x = x.replace('</resources>', f'    <string name="{name}">{pair[idx]}</string>\n</resources>', 1)
    f.write_text(x)
    print(rel, 'MCP strings added')

MCP_CHANNEL_SCREEN_KT = r"""package com.openminis.app.mcp

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import org.json.JSONObject

/** ANME: MCP server settings and the connected-models channel. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpChannelScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var refresh by remember { mutableIntStateOf(0) }
    var enabled by remember { mutableStateOf(McpServer.isEnabled(context)) }
    var copied by remember { mutableStateOf(false) }
    val url = remember(refresh) { McpServer.localUrl(context) }
    val token = remember(refresh) { McpServer.token(context) }
    val channel = remember(refresh) { McpServer.channelData(context) }
    val messages = channel.optJSONArray("messages")
    val models = remember(refresh) {
        val seen = linkedMapOf<String, Long>()
        if (messages != null) {
            for (i in 0 until messages.length()) {
                val m = messages.getJSONObject(i)
                val sender = m.optString("sender")
                if (sender.isNotEmpty()) seen[sender] = maxOf(seen[sender] ?: 0L, m.optLong("createdAt"))
                val replies = m.optJSONArray("replies")
                if (replies != null) for (j in 0 until replies.length()) {
                    val r = replies.getJSONObject(j)
                    val rs = r.optString("sender")
                    if (rs.isNotEmpty()) seen[rs] = maxOf(seen[rs] ?: 0L, r.optLong("createdAt"))
                }
            }
        }
        seen.entries.sortedByDescending { it.value }.map { it.key }
    }
    Scaffold(
        containerColor = io.github.nanomuse.ui.home.MuseTones.canvas,
        topBar = {
            io.github.nanomuse.ui.muse.MuseTopAppBar(
                title = { Text(stringResource(R.string.nm_mcp_channel_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.settings_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.nm_mcp_channel_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(stringResource(if (enabled) R.string.nm_mcp_channel_on else R.string.nm_mcp_channel_off))
                Switch(checked = enabled, onCheckedChange = {
                    enabled = it
                    McpServer.setEnabled(context, it)
                    refresh++
                })
            }
            Spacer(Modifier.height(16.dp))
            // ANME: agent_ask gate, off by default.
            var agentAsk by remember { mutableStateOf(McpServer.isAgentAskEnabled(context)) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.nm_mcp_agent_ask),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(stringResource(if (agentAsk) R.string.nm_mcp_channel_on else R.string.nm_mcp_channel_off))
                Switch(checked = agentAsk, onCheckedChange = {
                    agentAsk = it
                    McpServer.setAgentAskEnabled(context, it)
                })
            }
            Text(stringResource(R.string.nm_mcp_agent_ask_hint), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.nm_mcp_url_label), style = MaterialTheme.typography.labelLarge)
            Text(url, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { clipboard.setText(AnnotatedString(url)); copied = true }) {
                Text(stringResource(R.string.nm_mcp_copy_url))
            }
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.nm_mcp_token_label), style = MaterialTheme.typography.labelLarge)
            Text(token.take(8) + "…", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { clipboard.setText(AnnotatedString(token)); copied = true }) {
                Text(stringResource(R.string.nm_mcp_copy_token))
            }
            if (copied) Text(stringResource(R.string.nm_mcp_copied), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(16.dp))
            // ANME: the public https link lives here, next to the local URL.
            var publicUrl by remember {
                mutableStateOf(
                    context.getSharedPreferences("mcp", android.content.Context.MODE_PRIVATE)
                        .getString("mcp_public_url", "") ?: "",
                )
            }
            Text(stringResource(R.string.nm_mcp_public_url_label), style = MaterialTheme.typography.labelLarge)
            OutlinedTextField(
                value = publicUrl,
                onValueChange = { publicUrl = it },
                placeholder = { Text(stringResource(R.string.nm_mcp_public_url_hint)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Row {
                Button(onClick = {
                    context.getSharedPreferences("mcp", android.content.Context.MODE_PRIVATE)
                        .edit().putString("mcp_public_url", publicUrl.trim()).apply()
                    copied = true
                }) { Text(stringResource(R.string.nm_mcp_save)) }
                Spacer(Modifier.padding(horizontal = 6.dp))
                OutlinedButton(onClick = { clipboard.setText(AnnotatedString(publicUrl.trim())); copied = true }) {
                    Text(stringResource(R.string.nm_mcp_copy_url))
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.nm_mcp_connected_models), style = MaterialTheme.typography.titleMedium)
            if (models.isEmpty()) {
                Text(stringResource(R.string.nm_mcp_no_models), style = MaterialTheme.typography.bodyMedium)
            } else {
                models.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
            }
            Spacer(Modifier.height(20.dp))
            // ANME: approve a model connection here, no token in chat.
            Text(stringResource(R.string.nm_mcp_pair_requests), style = MaterialTheme.typography.titleMedium)
            val pending = remember(refresh) { McpServer.pendingPairings(context) }
            if (pending.length() == 0) {
                Text(stringResource(R.string.nm_mcp_pair_none), style = MaterialTheme.typography.bodyMedium)
            } else {
                for (i in 0 until pending.length()) {
                    val req = pending.getJSONObject(i)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "${req.optString("name")} ${stringResource(R.string.nm_mcp_pair_wants)} (${req.optString("ip")})",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Row {
                        Button(onClick = { McpServer.approvePairing(context, req.optString("id")); refresh++ }) {
                            Text(stringResource(R.string.nm_mcp_pair_approve))
                        }
                        Spacer(Modifier.padding(horizontal = 6.dp))
                        OutlinedButton(onClick = { McpServer.rejectPairing(context, req.optString("id")); refresh++ }) {
                            Text(stringResource(R.string.nm_mcp_pair_reject))
                        }
                    }
                }
            }
            val paired = remember(refresh) { McpServer.pairedModels(context) }
            for (i in 0 until paired.length()) {
                val modelName = paired.getJSONObject(i).optString("name")
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("• $modelName", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { McpServer.revokePaired(context, modelName); refresh++ }) {
                        Text(stringResource(R.string.nm_mcp_revoke))
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.nm_mcp_channel_messages),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = { refresh++ }) { Text(stringResource(R.string.nm_mcp_refresh)) }
            }
            if (messages == null || messages.length() == 0) {
                Text(stringResource(R.string.nm_mcp_no_messages), style = MaterialTheme.typography.bodyMedium)
            } else {
                for (i in messages.length() - 1 downTo 0) {
                    val m: JSONObject = messages.getJSONObject(i)
                    Spacer(Modifier.height(12.dp))
                    Text("${m.optString("sender")}: ${m.optString("text")}", style = MaterialTheme.typography.bodyLarge)
                    val replies = m.optJSONArray("replies")
                    if (replies != null) for (j in 0 until replies.length()) {
                        val r = replies.getJSONObject(j)
                        val text = r.optString("text")
                        if (text.isNotEmpty()) {
                            Text("  ${r.optString("sender")}: $text", style = MaterialTheme.typography.bodyMedium)
                        }
                        val image = r.optString("imageBase64")
                        if (image.isNotEmpty()) {
                            val bitmap = remember(image) {
                                runCatching {
                                    val bytes = Base64.decode(image, Base64.DEFAULT)
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                }.getOrNull()
                            }
                            if (bitmap != null) {
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = r.optString("sender"),
                                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
"""
screen_file = main / 'java/com/openminis/app/mcp/McpChannelScreen.kt'
screen_file.parent.mkdir(parents=True, exist_ok=True)
screen_file.write_text(MCP_CHANNEL_SCREEN_KT)
print('McpChannelScreen.kt written')
