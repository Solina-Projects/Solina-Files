package ir.solina.files.core.mcp

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import ir.solina.files.BuildConfig
import ir.solina.files.core.archive.ArchiveReader
import ir.solina.files.core.search.ArchiveSearch
import ir.solina.files.core.search.SearchEngine
import ir.solina.files.core.search.SearchEvent
import ir.solina.files.core.search.SearchQuery
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File

sealed interface McpStatus {
    data object Stopped : McpStatus
    data class Running(val port: Int) : McpStatus
    data class Error(val message: String) : McpStatus
}

/**
 * Batch A1: a local MCP server (JSON-RPC 2.0 over HTTP) so AI tools on the
 * same device can drive the app's file, search and archive engines.
 *
 * Strict access policy:
 * - Listens only on 127.0.0.1; nothing is reachable from the network.
 * - Every /mcp request must carry `Authorization: Bearer <token>`; the token
 *   is generated on first use and shown in Settings.
 * - Every path argument must resolve (canonically, so symlinks cannot escape)
 *   inside one of the explicitly allowed roots from Settings.
 * - Read-only tools only: list, read, search and archive inspection. There
 *   is no tool that writes, moves or deletes anything.
 */
object McpServer {

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    @Volatile
    private var config: McpConfig = McpConfig()

    private var server: EmbeddedServer<*, *>? = null

    private val _status = MutableStateFlow<McpStatus>(McpStatus.Stopped)
    val status: StateFlow<McpStatus> = _status.asStateFlow()

    val isRunning: Boolean get() = server != null

    suspend fun ensureStarted(context: Context) {
        val cfg = McpSettings.snapshot(context)
        if (!cfg.enabled) return
        start(context, cfg)
    }

    /** Re-read settings after a change on the settings page. Restarts only when the port changed. */
    suspend fun refresh(context: Context) {
        mutex.withLock {
            val cfg = McpSettings.snapshot(context)
            val wasRunning = server != null
            val token = if (cfg.token.isBlank()) McpSettings.ensureToken(context) else cfg.token
            config = cfg.copy(token = token)
            if (!cfg.enabled) {
                stopLocked()
                return
            }
            if (wasRunning) {
                val running = _status.value as? McpStatus.Running
                if (running?.port == cfg.port) return
                stopLocked()
            }
            startLocked(context, cfg.copy(token = token))
        }
    }

    suspend fun start(context: Context, cfg: McpConfig) {
        mutex.withLock {
            if (server != null) return
            startLocked(context, cfg)
        }
    }

    suspend fun stop() {
        mutex.withLock { stopLocked() }
    }

    private suspend fun startLocked(context: Context, cfg: McpConfig) {
        stopLocked()
        val token = McpSettings.ensureToken(context)
        config = cfg.copy(token = token)
        try {
            val s = embeddedServer(CIO, host = "127.0.0.1", port = cfg.port) { module() }.start(wait = false)
            server = s
            val actual = runCatching { s.engine.resolvedConnectors().first().port }.getOrDefault(cfg.port)
            _status.value = McpStatus.Running(actual)
        } catch (e: Exception) {
            server = null
            _status.value = McpStatus.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun stopLocked() {
        server?.stop(gracePeriodMillis = 200, timeoutMillis = 2_000)
        server = null
        _status.value = McpStatus.Stopped
    }

    private fun Application.module() {
        routing {
            get("/health") {
                call.respondText("""{"status":"ok"}""", ContentType.Application.Json)
            }
            post("/mcp") {
                val body = runCatching { call.receiveText() }.getOrNull()
                val req = body?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
                if (req == null) {
                    call.respondText(errorJson(null, -32700, "Parse error"), ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@post
                }
                val id = req["id"]
                val auth = call.request.headers[HttpHeaders.Authorization]
                    ?.removePrefix("Bearer ")?.trim()
                if (auth == null || config.token.isBlank() || auth != config.token) {
                    call.respondText(errorJson(id, -32001, "Unauthorized"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                    return@post
                }
                val method = req["method"]?.jsonPrimitive?.contentOrNull
                val params = req["params"]?.jsonObject
                val response = try {
                    when (method) {
                        "initialize" -> resultJson(
                            id,
                            buildJsonObject {
                                put("protocolVersion", "2024-11-05")
                                put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                                put(
                                    "serverInfo",
                                    buildJsonObject {
                                        put("name", "solina-files-mcp")
                                        put("version", BuildConfig.VERSION_NAME)
                                    },
                                )
                            },
                        )
                        "ping" -> resultJson(id, buildJsonObject {})
                        "tools/list" -> resultJson(
                            id,
                            buildJsonObject { put("tools", buildJsonArray { toolSchemas().forEach { add(it) } }) },
                        )
                        "tools/call" -> resultJson(id, handleToolCall(params))
                        else -> errorJson(id, -32601, "Method not found: $method")
                    }
                } catch (e: Exception) {
                    errorJson(id, -32000, e.message ?: e.javaClass.simpleName)
                }
                call.respondText(response, ContentType.Application.Json)
            }
        }
    }

    private fun resultJson(id: kotlinx.serialization.json.JsonElement?, result: JsonObject): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            put("result", result)
        }.toString()

    private fun errorJson(id: kotlinx.serialization.json.JsonElement?, code: Int, message: String): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("message", message)
                },
            )
        }.toString()

    private suspend fun handleToolCall(params: JsonObject?): JsonObject {
        val name = params?.get("name")?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("missing tool name")
        val args = params["arguments"]?.jsonObject ?: buildJsonObject {}
        val out = when (name) {
            "list_directory" -> toolListDirectory(args)
            "read_text_file" -> toolReadTextFile(args)
            "search_files" -> toolSearchFiles(args)
            "list_archive" -> toolListArchive(args)
            "read_archive_entry" -> toolReadArchiveEntry(args)
            "list_allowed_roots" -> buildJsonObject {
                put("roots", buildJsonArray { config.roots.forEach { add(JsonPrimitive(it)) } })
            }
            else -> throw IllegalArgumentException("unknown tool: $name")
        }
        return buildJsonObject {
            put(
                "content",
                buildJsonArray {
                    add(buildJsonObject { put("type", "text"); put("text", out.toString()) })
                },
            )
            put("isError", false)
        }
    }

    private fun toolSchemas(): List<JsonObject> {
        fun schema(vararg props: Pair<String, String>, required: List<String>): JsonObject =
            buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        props.forEach { (name, type) ->
                            put(name, buildJsonObject { put("type", type) })
                        }
                    },
                )
                put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            }

        fun tool(name: String, description: String, inputSchema: JsonObject): JsonObject =
            buildJsonObject {
                put("name", name)
                put("description", description)
                put("inputSchema", inputSchema)
            }

        return listOf(
            tool(
                "list_directory",
                "List a folder inside the allowed roots.",
                schema("path" to "string", required = listOf("path")),
            ),
            tool(
                "read_text_file",
                "Read a text file inside the allowed roots (capped, binary files rejected).",
                schema("path" to "string", "maxBytes" to "integer", required = listOf("path")),
            ),
            tool(
                "search_files",
                "Search file names and contents below a root inside the allowed roots; optionally also inside archives.",
                schema(
                    "root" to "string",
                    "namePattern" to "string",
                    "content" to "string",
                    "searchArchives" to "boolean",
                    "maxResults" to "integer",
                    required = listOf("root"),
                ),
            ),
            tool(
                "list_archive",
                "List the entries of an archive (ZIP/7z/RAR/TAR/…) inside the allowed roots.",
                schema("path" to "string", required = listOf("path")),
            ),
            tool(
                "read_archive_entry",
                "Read one text entry of an archive (ZIP/7z/TAR) inside the allowed roots.",
                schema("path" to "string", "entry" to "string", "maxBytes" to "integer", required = listOf("path", "entry")),
            ),
            tool(
                "list_allowed_roots",
                "List the folders this server is allowed to see.",
                schema(required = emptyList()),
            ),
        )
    }

    private fun stringArg(args: JsonObject, name: String): String =
        args[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("missing argument: $name")

    /** Canonicalizes [path] and rejects anything outside the allowed roots. */
    private fun resolveWithinRoots(path: String): File {
        val file = File(path).canonicalFile
        val allowed = config.roots.map { File(it).canonicalFile }
        val ok = allowed.any { root -> file == root || file.path.startsWith(root.path + File.separator) }
        if (!ok) throw SecurityException("path is outside the allowed folders")
        return file
    }

    private fun toolListDirectory(args: JsonObject): JsonObject {
        val dir = resolveWithinRoots(stringArg(args, "path"))
        if (!dir.isDirectory) throw IllegalArgumentException("not a directory")
        val children = dir.listFiles()
            ?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .orEmpty()
        return buildJsonObject {
            put("path", dir.absolutePath)
            put(
                "entries",
                buildJsonArray {
                    children.forEach { f ->
                        add(
                            buildJsonObject {
                                put("name", f.name)
                                put("path", f.absolutePath)
                                put("isDirectory", f.isDirectory)
                                put("size", f.length())
                                put("modified", f.lastModified())
                            },
                        )
                    }
                },
            )
        }
    }

    private fun toolReadTextFile(args: JsonObject): JsonObject {
        val maxBytes = (args["maxBytes"]?.jsonPrimitive?.longOrNull ?: 256 * 1024).coerceIn(1024, 1024 * 1024)
        val file = resolveWithinRoots(stringArg(args, "path"))
        if (!file.isFile) throw IllegalArgumentException("not a file")
        val (bytes, truncated) = readCapped(file, maxBytes)
        if (bytes.take(minOf(bytes.size, 8000)).any { it == 0.toByte() }) {
            throw IllegalArgumentException("binary file")
        }
        return buildJsonObject {
            put("path", file.absolutePath)
            put("size", file.length())
            put("truncated", truncated)
            put("text", String(bytes, Charsets.UTF_8))
        }
    }

    private suspend fun toolSearchFiles(args: JsonObject): JsonObject {
        val root = resolveWithinRoots(stringArg(args, "root"))
        val namePattern = args["namePattern"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val content = args["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val maxResults = (args["maxResults"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(1, 200)
        val searchArchives = args["searchArchives"]?.jsonPrimitive?.booleanOrNull ?: false
        val query = SearchQuery(
            root = root.absolutePath,
            namePattern = namePattern,
            content = content,
            maxResults = maxResults,
            searchArchives = searchArchives,
        )
        val found = ArrayList<JsonObject>()
        var scanned = 0
        SearchEngine.search(query).collect { event ->
            when (event) {
                is SearchEvent.Progress -> scanned = event.scanned
                is SearchEvent.Found -> found += buildJsonObject {
                    put("path", event.result.item.path)
                    put("name", event.result.item.name)
                    put("isDirectory", event.result.item.isDirectory)
                    put("contentHits", event.result.contentHits.size)
                    event.result.contentHits.firstOrNull()?.let { hit ->
                        put("line", hit.line)
                        put("preview", hit.preview)
                    }
                    put("archiveHits", event.result.archiveHits.size)
                    event.result.archiveHits.firstOrNull()?.let { hit ->
                        put("archiveEntry", hit.entryPath)
                        put("archiveLine", hit.line)
                        put("archivePreview", hit.preview)
                    }
                }
                is SearchEvent.Finished -> Unit
            }
        }
        return buildJsonObject {
            put("scanned", scanned)
            put("results", buildJsonArray { found.forEach { add(it) } })
        }
    }

    private fun toolListArchive(args: JsonObject): JsonObject {
        val file = resolveWithinRoots(stringArg(args, "path"))
        if (!file.isFile || !ArchiveReader.supports(file.name)) throw IllegalArgumentException("not a supported archive")
        val entries = ArchiveReader.list(file)
        return buildJsonObject {
            put("path", file.absolutePath)
            put(
                "entries",
                buildJsonArray {
                    entries.forEach { e ->
                        add(
                            buildJsonObject {
                                put("path", e.path)
                                put("isDirectory", e.isDirectory)
                                put("size", e.size)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun toolReadArchiveEntry(args: JsonObject): JsonObject {
        val file = resolveWithinRoots(stringArg(args, "path"))
        val entry = stringArg(args, "entry")
        val maxBytes = (args["maxBytes"]?.jsonPrimitive?.longOrNull ?: 256 * 1024).coerceIn(1024, 1024 * 1024)
        val text = ArchiveSearch.readArchiveEntryText(file, entry, maxBytes)
            ?: throw IllegalArgumentException("entry not found or not readable text")
        return buildJsonObject {
            put("path", file.absolutePath)
            put("entry", entry)
            put("text", text.text)
            put("truncated", text.truncated)
        }
    }

    private fun readCapped(file: File, maxBytes: Long): Pair<ByteArray, Boolean> {
        file.inputStream().buffered().use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            var truncated = false
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (total + n > maxBytes) {
                    out.write(buf, 0, (maxBytes - total).toInt())
                    truncated = true
                    break
                }
                out.write(buf, 0, n)
                total += n
            }
            return out.toByteArray() to truncated
        }
    }
}
