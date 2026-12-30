package app.pocketagent.ai

import app.pocketagent.data.ToolError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Python code interpreter for Work mode on non-Claude services (Gemini, OpenAI, OpenRouter,
 * Groq, DeepSeek, Ollama, etc.).
 *
 * - On Linux/Windows desktops with Python installed, executes scripts locally inside the workspace
 *   folder (60s timeout) so real files can be created and inspected.
 * - On Android (or desktops without Python), runs Python in Gemini's cloud `code_execution` sandbox
 *   when a Gemini API key is connected, saving any generated chart images to the chat attachments.
 */
class CodeRunner(
    private val workspaceDir: File,
    private val attachDir: File,
    private val secret: (String) -> String?,
    private val isDesktop: Boolean,
    private val geminiUrl: String = "https://generativelanguage.googleapis.com/v1beta",
) {
    private val http by lazy {
        appClient().followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .callTimeout(110, TimeUnit.SECONDS)
            .build()
    }

    private val localPython: String? by lazy {
        if (!isDesktop) return@lazy null
        for (cmd in listOf("python3", "python")) {
            val ok = runCatching {
                val p = ProcessBuilder(cmd, "--version").redirectErrorStream(true).start()
                p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)
            if (ok) return@lazy cmd
        }
        null
    }

    private fun geminiKey(): String? = secret(Providers.vaultKey("gemini"))?.takeIf { it.isNotBlank() }

    /** True when either local Python (desktop) or Gemini's cloud code sandbox is usable. */
    fun available(): Boolean = localPython != null || (!Net.offline && geminiKey() != null)

    fun run(code: String): String {
        val src = code.trim()
        if (src.isEmpty()) throw ToolError("Field \"code\" must contain Python code to run.")
        localPython?.let { return runLocal(it, src) }
        val key = geminiKey() ?: throw ToolError("No Python interpreter is available on this device. Install Python (desktop) or add a Gemini key in Settings for cloud code execution.")
        return runGeminiSandbox(key, src)
    }

    private fun runLocal(python: String, code: String): String {
        workspaceDir.mkdirs()
        val before = snapshotFiles(workspaceDir)
        val script = File.createTempFile("mypai_run_", ".py", workspaceDir)
        return try {
            script.writeText(code, Charsets.UTF_8)
            val proc = ProcessBuilder(python, "-u", script.name)
                .directory(workspaceDir)
                .redirectErrorStream(true)
                .start()
            val outBuf = StringBuilder()
            val reader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        for (line in lines) {
                            if (outBuf.length < MAX_OUT) outBuf.append(line).append('\n')
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(TIMEOUT_SEC, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                reader.join(2000)
                throw ToolError("Code timed out after ${TIMEOUT_SEC}s.\nPartial output:\n${outBuf.toString().take(4000)}")
            }
            reader.join(3000)
            val exit = proc.exitValue()
            val after = snapshotFiles(workspaceDir)
            val changed = after.filter { (k, v) -> k != script.name && before[k] != v }.keys.sorted()
            buildString {
                append("Exit code: ").append(exit).append('\n')
                val txt = outBuf.toString().trimEnd()
                if (txt.isNotEmpty()) append("Output:\n").append(txt.take(MAX_OUT)).append('\n')
                else append("(no output)\n")
                if (changed.isNotEmpty()) append("Files created/updated in workspace: ").append(changed.joinToString(", ")).append('\n')
            }.trim()
        } finally {
            script.delete()
        }
    }

    private fun runGeminiSandbox(key: String, code: String): String {
        val body = buildJsonObject {
            putJsonArray("contents") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        add(buildJsonObject {
                            put("text", "Execute the following Python code exactly as written using the code execution tool, and report the exact stdout/stderr output:\n```python\n$code\n```")
                        })
                    }
                })
            }
            putJsonArray("tools") {
                add(buildJsonObject { putJsonObject("code_execution") {} })
            }
        }
        val req = Request.Builder()
            .url("$geminiUrl/models/gemini-flash-latest:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val respText = http.newCall(req).execute().use { r ->
            val t = r.body.string()
            if (!r.isSuccessful) {
                val msg = runCatching { parseObject(t)?.obj("error")?.str("message") }.getOrNull() ?: "HTTP ${r.code}"
                throw ToolError("Cloud code execution failed: $msg")
            }
            t
        }
        val root = parseObject(respText) ?: throw ToolError("Cloud code execution returned invalid JSON.")
        val parts = (root.arr("candidates")?.firstOrNull() as? JsonObject)?.obj("content")?.arr("parts") ?: JsonArray(emptyList())
        val outputs = ArrayList<String>()
        val texts = ArrayList<String>()
        val savedImgs = ArrayList<String>()
        for (el in parts) {
            val p = el as? JsonObject ?: continue
            p.obj("codeExecutionResult")?.let { res ->
                val outcome = res.str("outcome").orEmpty()
                val out = res.str("output").orEmpty().trimEnd()
                outputs += if (outcome == "OUTCOME_OK") out.ifEmpty { "(no output)" } else "[$outcome]\n$out"
            }
            p.obj("inlineData")?.let { data ->
                val mime = data.str("mimeType").orEmpty()
                val b64 = data.str("data").orEmpty()
                if (mime.startsWith("image/") && b64.isNotBlank()) {
                    runCatching {
                        val bytes = Base64.getDecoder().decode(b64.trim())
                        val ext = when { mime.contains("jpeg") || mime.contains("jpg") -> "jpg"; mime.contains("webp") -> "webp"; else -> "png" }
                        attachDir.mkdirs()
                        val file = File(attachDir, "gen-${UUID.randomUUID()}.$ext")
                        file.writeBytes(bytes)
                        savedImgs += "att/${file.name}"
                    }
                }
            }
            p.str("text")?.takeIf { it.isNotBlank() }?.let { texts += it.trim() }
        }
        return buildString {
            if (outputs.isNotEmpty()) append("Output:\n").append(outputs.joinToString("\n---\n").take(MAX_OUT)).append('\n')
            else if (texts.isNotEmpty()) append(texts.joinToString("\n").take(MAX_OUT)).append('\n')
            else append("(no output)\n")
            if (savedImgs.isNotEmpty()) append("Generated image(s) shown in chat: ").append(savedImgs.joinToString(", "))
        }.trim()
    }

    private fun snapshotFiles(dir: File): Map<String, Long> =
        dir.walkTopDown().maxDepth(3).filter { it.isFile }.associate { it.relativeTo(dir).path to it.lastModified() }

    companion object {
        const val TOOL_NAME = "run_code"
        private const val TIMEOUT_SEC = 60L
        private const val MAX_OUT = 60_000
    }
}
