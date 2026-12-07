package com.pocketforge.ai.agent

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.pocketforge.ai.core.Sandbox
import com.pocketforge.ai.data.AppConfig
import com.pocketforge.ai.data.ChatMessage
import com.pocketforge.ai.data.ChatTransfer
import com.pocketforge.ai.data.ConfigRepository
import com.pocketforge.ai.data.MsgUi
import com.pocketforge.ai.data.SessionStore
import com.pocketforge.ai.data.StepStatus
import com.pocketforge.ai.data.StepUi
import com.pocketforge.ai.data.ToolCall
import com.pocketforge.ai.data.ToolResult
import com.pocketforge.ai.data.UiState
import com.pocketforge.ai.net.AiClient
import com.pocketforge.ai.net.AiEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 代理循环：一条用户消息 → N 轮「模型输出 / 工具执行」，每步折叠成一张卡片。
 * 技能闸门（skillsGate）在这里强制生效：没读完技能就写文件会被工具层拒绝。
 */
class AgentEngine(context: Context, private val configRepo: ConfigRepository) {

    companion object {
        private const val ROUND_TIMEOUT_MS = 300_000L
    }

    private val appContext = context.applicationContext
    private val updater = com.pocketforge.ai.update.UpdateManager(appContext) { configRepo.config.value }
    private val sandbox = Sandbox(appContext) { configRepo.config.value }
    private val skills = SkillLibrary(appContext)
    private val client = AiClient()
    private val sessionStore = SessionStore(File(appContext.filesDir, "sessions"))
    private val personas = com.pocketforge.ai.data.PersonaStore(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var stopRequested = false
    private var sessionKey: String = "main"
    private var job: Job? = null
    private var lastTextEmit = 0L
    private val history = mutableListOf<ChatMessage>()
    private var indexRead = false
    private val readSkills = linkedSetOf<String>()

    private val taskPrefs get() = appContext.getSharedPreferences("pf-task", Context.MODE_PRIVATE)

    private fun markPending(goal: String) {
        runCatching { taskPrefs.edit().putString("goal", goal).putLong("at", System.currentTimeMillis()).apply() }
    }

    fun clearPendingTask() = runCatching { taskPrefs.edit().remove("goal").apply() }

    /** 上次没跑完的任务（进程被杀、断电、手动强停），重启后可一键继续 */
    fun pendingTask(): String? {
        if (_ui.value.busy) return null
        val goal = taskPrefs.getString("goal", null)?.takeIf { it.isNotBlank() } ?: return null
        val at = taskPrefs.getLong("at", 0L)
        if (System.currentTimeMillis() - at > 24 * 3600_000L) {
            clearPendingTask()
            return null
        }
        return goal
    }

    fun discardPendingTask() = clearPendingTask()

    private val noRecallFile = File(appContext.filesDir, "no-recall.json")

    private var noRecall: Boolean = false

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val tools = ToolRegistry(
        context = appContext,
        sandbox = sandbox,
        skills = skills,
        configProvider = { configRepo.config.value },
        isUnlocked = { indexRead && readSkills.contains("boundaries.md") },
        onIndexRead = {
            indexRead = true
            _ui.update { it.copy(skillsLoaded = true) }
        },
        onSkillRead = { name -> readSkills.add(name) },
        onPlan = { plan ->
            _ui.update { it.copy(plan = plan) }
            runCatching {
                val dir = activeProjectDir() ?: return@runCatching
                val st = projectState(dir)
                st.put("plan", org.json.JSONArray().also { arr -> plan.forEach { arr.put(it.text) } })
                st.put("updated", System.currentTimeMillis())
                stateFile(dir).writeText(st.toString())
            }
        },
        onProjectOpened = { name -> _ui.update { it.copy(projectName = name) } },
        onHostKeyLearned = { fingerprint ->
            runCatching { configRepo.save(configRepo.config.value.copy(termuxHostKey = fingerprint)) }
        },
        updateCheck = {
            val r = updater.check()
            buildString {
                appendLine(r.message)
                val rel = r.release
                if (rel != null) {
                    appendLine("tag: ${rel.tag}")
                    appendLine("apk: ${rel.apkSize / 1048576}MB")
                    appendLine("页面: ${rel.htmlUrl}")
                    if (rel.notes.isNotBlank()) {
                        appendLine()
                        appendLine(rel.notes.take(600))
                    }
                }
            }.toString()
        },
        updateInstall = { updater.install(updater.download()) },
        projectScopeProvider = { activeProjectDir() },
        imageGenerate = { prompt, size, model ->
            runCatching {
                require(prompt.isNotBlank()) { "缺少提示词 prompt" }
                val cfg = configRepo.config.value
                val provider = cfg.imageProvider.ifBlank { "pollinations" }
                if (provider != "pollinations" && cfg.apiKey.isBlank()) {
                    ToolResult(false, "选了 OpenAI 兼容生图通道但没配 Key；想免费用图就把设置里的生图通道切成 Pollinations")
                } else {
                    val outDir = imageDir().apply { mkdirs() }
                    val res = com.pocketforge.ai.core.ImageClient().generate(
                        cfg.copy(imageModel = model.ifBlank { cfg.imageModel }),
                        prompt,
                        size.ifBlank { cfg.imageSize },
                        1,
                        outDir,
                    )
                    val abs = res.files.first().absolutePath
                    ToolResult(true, res.message, "image=" + abs)
                }
            }.getOrElse { ToolResult(false, "生图失败：${it.message}") }
        },
    )

    init {
        restoreSession()
    }

    // ---------------- 对外 API ----------------

    fun send(text: String) {
        val input = text.trim()
        if (input.isEmpty() || _ui.value.busy) return
        stopRequested = false
        // 一旦开始长任务，就确保前台服务在跑（用户开过后台常驻时）
        runCatching {
            if (com.pocketforge.ai.service.KeepAliveService.isEnabled(appContext)) {
                com.pocketforge.ai.service.KeepAliveService.start(appContext)
            }
        }
        clearPendingTask()
        markPending(input)
        history.add(ChatMessage(role = "user", content = input))
        _ui.update {
            it.copy(messages = it.messages + MsgUi(newId(), "user", input), busy = true, lastError = null)
        }

        val config = configRepo.config.value
        if (config.apiKey.isBlank()) {
            val reply = buildString {
                appendLine("还没配置 API Key，我暂时没法联网回答。")
                appendLine()
                appendLine("去底部「设置」：")
                appendLine("1. Base URL 填到 /v1（例：https://api.openai.com/v1）")
                appendLine("2. 填 API Key，点「保存配置」")
                appendLine("3. 点「测试连接」，看到「连接成功」就回来发这句")
                append("4. 想读写手机目录的话，顺手把「所有文件访问」授权了")
            }
            history.add(ChatMessage(role = "assistant", content = reply))
            _ui.update {
                it.copy(
                    messages = it.messages + MsgUi(newId(), "assistant", reply),
                    busy = false,
                    lastError = "未配置 API Key",
                )
            }
            sessionStore.save(sessionKey, history)
            return
        }

        job = scope.launch {
            var succeeded = false
            try {
                runLoop()
                succeeded = true
            } catch (ce: CancellationException) {
                _ui.update { st ->
                    st.copy(busy = false, messages = st.messages.map { m -> if (m.streaming) m.copy(streaming = false) else m })
                }
                throw ce
            } catch (t: Throwable) {
                Log.e("AgentEngine", "回合执行失败", t)
                _ui.update { st ->
                    st.copy(
                        busy = false,
                        lastError = t.message ?: t.javaClass.simpleName,
                        messages = st.messages.map { m ->
                            when {
                                m.streaming && m.text.isBlank() -> m.copy(
                                    text = "这轮没拿到有效回复，可能网络中断或超时。再发一次，或到设置点「测试连接」检查通道。",
                                    streaming = false,
                                )
                                m.streaming -> m.copy(streaming = false)
                                else -> m
                            }
                        },
                    )
                }
            } finally {
                _ui.update { st ->
                    st.copy(
                        busy = false,
                        messages = st.messages.map { m -> if (m.streaming) m.copy(streaming = false) else m },
                    )
                }
                sessionStore.save(sessionKey, history)
                if (succeeded) clearPendingTask()
            }
        }
    }

    /** 用户点「停止」：立刻断流 + 取消协程 + 马上把 UI 恢复成可输入状态（不等协程收尾） */
    fun stop() {
        stopRequested = true
        client.cancel()
        job?.cancel()
        _ui.update { st ->
            st.copy(
                busy = false,
                messages = st.messages
                    .filterNot { it.streaming && it.text.isBlank() && it.steps.isEmpty() }
                    .map { if (it.streaming) it.copy(streaming = false, text = it.text.ifBlank { "已停止" }) else it },
                lastError = null,
            )
        }
        runCatching { sessionStore.save(sessionKey, history) }
    }

    fun clearSession() {
        job?.cancel()
        history.clear()
        readSkills.clear()
        indexRead = false
        sessionStore.clear(sessionKey)
        val title = sessionStore.title(sessionKey, "主对话")
        _ui.value = UiState(projectName = title, sessionTitle = title)
    }

    // ---------------- 多会话（一个项目一个对话页） ----------------

    // ---------------- 防撤回 / 消息编辑 ----------------

    private fun noRecallMap(): org.json.JSONObject = runCatching {
        if (noRecallFile.exists()) org.json.JSONObject(noRecallFile.readText()) else org.json.JSONObject()
    }.getOrDefault(org.json.JSONObject())

    private fun persistNoRecall(key: String, on: Boolean) {
        runCatching {
            val obj = noRecallMap()
            obj.put(key, on)
            noRecallFile.writeText(obj.toString())
        }
    }

    // ---------------- 项目上下文与进度 ----------------

    /** 当前会话绑定的项目目录；非项目会话返回 null */
    private fun activeProjectDir(): File? {
        if (!sessionKey.startsWith("project-")) return null
        val slug = sessionKey.removePrefix("project-")
        val dir = File(sandbox.workspace(), "projects/" + slug)
        return if (dir.isDirectory) dir else null
    }

    private fun stateFile(dir: File): File = File(dir, ".pocketforge/state.json").apply { parentFile?.mkdirs() }

    fun projectState(dir: File): JSONObject = runCatching {
        val f = stateFile(dir)
        if (f.exists()) JSONObject(f.readText()) else JSONObject()
    }.getOrDefault(JSONObject())

    /** 每步工具执行后写进状态与 PROGRESS.md，AI 下次进来能接上 */
    private fun noteProgress(label: String, ok: Boolean, detail: String) {
        runCatching {
            val dir = activeProjectDir() ?: return@runCatching
            val stamp = java.text.SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            val line = "- $stamp · $label · " + (if (ok) "完成" else "失败") + " · " + detail.replace("\n", " ").take(120)
            val progress = File(dir, "PROGRESS.md")
            if (!progress.exists()) {
                progress.writeText("# PROGRESS.md · 施工日志\n\n> 每一步自动追加；AI 开工前先读这个文件，从最后一行接着做。\n\n")
            }
            progress.appendText(line + "\n")

            val st = projectState(dir)
            val steps = st.optJSONArray("steps") ?: org.json.JSONArray()
            steps.put(line)
            val trimmed = org.json.JSONArray()
            (maxOf(0, steps.length() - 30) until steps.length()).forEach { trimmed.put(steps.optString(it)) }
            st.put("steps", trimmed)
            st.put("updated", System.currentTimeMillis())
            st.put("last", line)
            stateFile(dir).writeText(st.toString())
        }
    }

    /** 给系统提示用的项目摘要 */
    private fun projectBrief(): String {
        val dir = activeProjectDir() ?: return ""
        val st = projectState(dir)
        val goal = st.optString("goal", "")
        val plan = st.optJSONArray("plan")?.let { arr -> (0 until arr.length()).joinToString("；") { arr.optString(it) } } ?: ""
        val last = st.optString("last", "")
        return buildString {
            appendLine()
            appendLine("## 当前项目（已绑定）")
            appendLine("项目目录：projects/" + dir.name + "（写入只能发生在这里）")
            if (goal.isNotBlank()) appendLine("目标：" + goal)
            if (plan.isNotBlank()) appendLine("计划：" + plan)
            if (last.isNotBlank()) appendLine("上次做到哪一步：" + last)
            appendLine("开工顺序：先 fs_read PROGRESS.md 看最后一行，再 fs_read PROJECT.md 与 README.md，然后 plan_set 更新计划，再动手。")
            appendLine("每完成一步都会自动追加到 PROGRESS.md，不要把已经做完的事重做。")
        }
    }

    // ---------------- 用量统计 ----------------

    private val usagePrefs get() = appContext.getSharedPreferences("pf-usage", Context.MODE_PRIVATE)

    private fun bumpUsage(promptChars: Int, outChars: Int) {
        usagePrefs.edit()
            .putInt("requests", usagePrefs.getInt("requests", 0) + 1)
            .putLong("inChars", usagePrefs.getLong("inChars", 0) + promptChars)
            .putLong("outChars", usagePrefs.getLong("outChars", 0) + outChars)
            .apply()
    }

    fun usageSummary(): String = runCatching {
        val req = usagePrefs.getInt("requests", 0)
        val inC = usagePrefs.getLong("inChars", 0)
        val outC = usagePrefs.getLong("outChars", 0)
        if (req == 0) "还没有请求记录" else
            "请求 $req 次 · 输入约 ${inC / 1000}K 字 · 输出约 ${outC / 1000}K 字"
    }.getOrElse { "读取失败" }

    fun resetUsage() {
        usagePrefs.edit().clear().apply()
    }

    // ---------------- 会话搜索 / 管理 ----------------

    fun searchChats(query: String): List<com.pocketforge.ai.data.SessionHit> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return runCatching {
            sessions().flatMap { (key, title, _) ->
                sessionStore.load(key)
                    .filter { it.role == "user" || it.role == "assistant" }
                    .mapNotNull { msg ->
                        val text = msg.content.orEmpty()
                        val idx = text.indexOf(q, ignoreCase = true)
                        if (idx < 0) null else {
                            val start = (idx - 30).coerceAtLeast(0)
                            val end = (idx + q.length + 60).coerceAtMost(text.length)
                            com.pocketforge.ai.data.SessionHit(key, title, text.substring(start, end).replace("\n", " "))
                        }
                    }
                    .take(6)
            }.take(40)
        }.getOrDefault(emptyList())
    }

    fun renameSession(key: String, title: String): String {
        sessionStore.setTitle(key, title.trim().ifEmpty { "未命名对话" })
        if (key == sessionKey) _ui.update { it.copy(sessionTitle = title, projectName = title) }
        return "已重命名"
    }

    fun deleteSession(key: String): String {
        if (_ui.value.busy) return "正在执行，先停下再删"
        sessionStore.clear(key)
        if (key == sessionKey) {
            history.clear()
            switchSession("main")
        }
        return "已删除对话页"
    }

    // ---------------- 文件读写（应用内编辑器） ----------------

    /** 项目打包成 zip，落到工作区 exports/ */
    fun exportProjectZip(name: String): String = runCatching {
        val ws = sandbox.workspace()
        val src = File(ws, "projects/" + name)
        require(src.exists()) { "项目不存在：$name" }
        val dir = File(ws, "exports").apply { mkdirs() }
        val zip = File(dir, name.replace(Regex("[^A-Za-z0-9\\u4e00-\\u9fff._-]"), "_") + ".zip")
        java.util.zip.ZipOutputStream(zip.outputStream().buffered()).use { out ->
            src.walkTopDown().filter { it.isFile && it.length() < 8 * 1024 * 1024 }.forEach { f ->
                val rel = f.path.removePrefix(src.path).trimStart('/')
                out.putNextEntry(java.util.zip.ZipEntry(rel))
                f.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        "已导出 exports/${zip.name}（${String.format("%.1fMB", zip.length() / 1048576.0)}）"
    }.getOrElse { "导出失败：${it.message}" }

    fun logSummary(): String = com.pocketforge.ai.core.CrashLogger.summary()

    fun latestLog(): String = com.pocketforge.ai.core.CrashLogger.latest()

    fun clearLogs(): String = com.pocketforge.ai.core.CrashLogger.clear()

    fun readFileText(path: String): String = runCatching {
        val f = sandbox.resolveRead(path)
        when {
            !f.exists() -> "文件不存在：$path"
            f.isDirectory -> "这是目录，先用文件列表进入具体文件"
            f.length() > 512 * 1024 -> "文件超过 512KB，请用 Termux 或 fs_read 分段读"
            else -> f.readText()
        }
    }.getOrElse { "读取失败：${it.message}" }

    fun saveFileText(path: String, content: String): String = runCatching {
        val rel = sandbox.relative(File(path))
        val ws = sandbox.workspace()
        DocLocks { ws }.check(rel, content, override = false)?.let { return it }
        val f = sandbox.resolveWrite(path)
        f.parentFile?.mkdirs()
        f.writeText(content)
        "已保存 ${content.length} 字"
    }.getOrElse { "保存失败：${it.message}" }

    fun isNoRecall(): Boolean = noRecallMap().optBoolean(sessionKey, false)

    /** 开启后，本会话已写完的内容不可编辑、不可撤回 */
    fun setNoRecall(on: Boolean): String {
        noRecall = on
        persistNoRecall(sessionKey, on)
        _ui.update { it.copy(noRecall = on) }
        return if (on) "已开启防撤回：本会话已写内容锁定，无法修改" else "已关闭防撤回"
    }

    /** 复制整段会话为纯文本 */
    fun copyTranscript(): String = _ui.value.messages.joinToString("\n\n") { m ->
        val role = if (m.role == "user") "我" else "助手"
        "【$role】\n" + m.text + m.steps.joinToString("") { st -> "\n· " + st.title }
    }

    /** 编辑一条消息；防撤回开启时直接拒绝 */
    fun editMessage(id: String, newText: String): String {
        if (isNoRecall()) return "防撤回已开启：本会话已写内容不可修改（可在设置里关闭后再改）"
        val target = _ui.value.messages.firstOrNull { it.id == id } ?: return "消息不存在"
        val old = target.text
        _ui.update { st -> st.copy(messages = st.messages.map { if (it.id == id) it.copy(text = newText, error = null) else it }) }
        // 同步历史里的对应消息，保证后续上下文一致
        if (target.role == "user" || target.role == "assistant") {
            val idx = history.indexOfLast { it.role == target.role && it.content == old }
            if (idx >= 0) {
                val calls = history[idx].toolCalls
                history[idx] = ChatMessage(role = target.role, content = newText, toolCalls = calls, toolCallId = history[idx].toolCallId)
            }
        }
        sessionStore.save(sessionKey, history)
        return "已修改"
    }

    fun currentSessionKey(): String = sessionKey

    fun sessionTitleOf(key: String): String =
        sessionStore.title(key, if (key == "main") "主对话" else "新对话")

    fun currentSessionTitle(): String = sessionStore.title(sessionKey, if (sessionKey == "main") "主对话" else sessionKey)

    /** 列出会话：key / 标题 / 消息条数 */
    fun sessions(): List<Triple<String, String, Int>> {
        val keys = (listOf("main") + sessionStore.keys()).distinct()
        return keys.map { key ->
            val title = sessionStore.title(key, if (key == "main") "主对话" else key)
            Triple(key, title, sessionStore.load(key).count { it.role == "user" || it.role == "assistant" })
        }
    }

    /** 切换会话：先保存当前，再载入目标 */
    fun switchSession(key: String): Boolean {
        if (key == sessionKey) return true
        job?.cancel()
        client.cancel()
        stopRequested = false
        sessionStore.save(sessionKey, history)
        history.clear()
        readSkills.clear()
        indexRead = false
        sessionKey = key
        history.addAll(sessionStore.load(key))
        val title = sessionStore.title(key, if (key == "main") "主对话" else key)
        val visible = history
            .filter { it.role == "user" || (it.role == "assistant" && !it.content.isNullOrBlank()) }
            .map { MsgUi(newId(), it.role, it.content.orEmpty()) }
        _ui.value = UiState(messages = visible, projectName = title, sessionTitle = title, noRecall = noRecallMap().optBoolean(key, false))
        return true
    }

    /** 新建一个会话页；key 为空则生成临时 key */
    fun newSession(title: String, key: String = "chat-" + System.currentTimeMillis()): String {
        job?.cancel()
        client.cancel()
        stopRequested = false
        sessionStore.save(sessionKey, history)
        sessionKey = key
        history.clear()
        readSkills.clear()
        indexRead = false
        sessionStore.setTitle(key, title)
        persistNoRecall(key, false)
        noRecall = false
        _ui.value = UiState(projectName = title, sessionTitle = title, noRecall = false)
        return key
    }

    fun slugOf(name: String): String = name.trim().lowercase()
        .replace(Regex("[^a-z0-9\\u4e00-\\u9fff]+"), "-")
        .trim('-').ifEmpty { "project-" + System.currentTimeMillis() }

    fun enterProjectSessionByName(name: String): String = enterProjectSession(slugOf(name), name)

    /** 只建页不切走：创建项目时后台预备一个对话页 */
    fun ensureProjectSession(name: String): String {
        val key = "project-" + slugOf(name)
        if (!sessionStore.exists(key)) {
            sessionStore.setTitle(key, name)
            sessionStore.save(key, emptyList())
            return "已为「$name」新建对话页"
        }
        return "「$name」已有对话页"
    }

    /** 项目专属会话：已存在则直接进入，否则新建并进入 */
    fun enterProjectSession(slug: String, title: String): String {
        val key = "project-" + slug
        runCatching {
            val dir = File(sandbox.workspace(), "projects/" + slug)
            if (dir.isDirectory) {
                val st = projectState(dir)
                if (st.optString("goal").isBlank()) {
                    st.put("goal", title)
                    st.put("updated", System.currentTimeMillis())
                    stateFile(dir).writeText(st.toString())
                }
                val progress = File(dir, "PROGRESS.md")
                if (!progress.exists()) {
                    progress.writeText("# PROGRESS.md · 施工日志\n\n> 每一步自动追加；AI 开工前先读这个文件，从最后一行接着做。\n")
                }
            }
        }
        val existed = sessionStore.exists(key)
        if (!existed) {
            sessionStore.setTitle(key, title)
            sessionStore.save(key, emptyList())
        }
        switchSession(key)
        sessionStore.setTitle(key, title)
        _ui.update { it.copy(projectName = title, sessionTitle = title) }
        return if (existed) "已进入「$title」的对话页" else "已为「$title」新建对话页"
    }

    fun workspacePath(): String = runCatching { sandbox.workspace().absolutePath }.getOrElse { "不可用" }

    fun hasAllFilesAccess(): Boolean = sandbox.hasAllFilesAccess()

    fun keyFingerprint(): String = configRepo.keyFingerprint()

    fun encryptedAtRest(): Boolean = configRepo.encryptedAtRest()

    fun saveConfig(config: AppConfig): Boolean = configRepo.save(config)

    fun currentConfig(): AppConfig = configRepo.config.value

    /** 权限与运行环境体检（给设置页展示，逐项列出可读/可写状态） */
    fun permissionReport(): String = buildString {
        val sdk = Build.VERSION.SDK_INT
        appendLine("系统：Android $sdk（${Build.MANUFACTURER} ${Build.MODEL}）")
        appendLine("所有文件访问：${if (sandbox.hasAllFilesAccess()) "已授权 ✓" else "未授权 ✗（只能写应用私有目录）"}")
        val readGranted = ContextCompat.checkSelfPermission(
            appContext, android.Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        appendLine("读存储权限：${if (readGranted) "已授权 ✓" else "未授权 ✗"}")
        appendLine("网络：INTERNET 已声明（无需运行时授权）")
        appendLine("工作区：${runCatching { sandbox.workspace().absolutePath }.getOrElse { "不可用 ✗" }}")
        val root = File("/storage/emulated/0")
        appendLine("手机根目录：${if (root.canRead()) "可读 ✓" else "不可读 ✗"}")
    }

    /** 真写一次再删掉，用来验证工作区是否真的可写 */
    fun storageSelfCheck(): String {
        val ws = runCatching { sandbox.workspace() }.getOrElse {
            return "写入自检失败：工作区不可用（${it.message}）"
        }
        return try {
            val probe = File(ws, ".pocketforge-write-test")
            probe.writeText("ok-${System.currentTimeMillis()}")
            val size = probe.length()
            probe.delete()
            "写入自检通过 ✓ ${ws.absolutePath}（探测 ${size}B，已清理）"
        } catch (t: Throwable) {
            "写入自检失败 ✗ ${ws.absolutePath}：${t.message}"
        }
    }

    fun testConnection(): String = client.ping(configRepo.config.value)

    fun projectNames(): List<String> = runCatching {
        sandbox.projectsDir().listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted() ?: emptyList()
    }.getOrElse { emptyList() }

    fun installSkills(): String = runCatching {
        val count = skills.installTo(sandbox.workspace(), force = false)
        "已同步 $count 个内置技能 → ${skills.skillsDir(sandbox.workspace()).absolutePath}"
    }.getOrElse { "安装失败：${it.message}" }

    fun skillEntries(): List<Pair<String, String>> = SkillLibrary.ENTRIES

    fun skillText(name: String): String = skills.read(name, runCatching { sandbox.workspace() }.getOrNull())

    /** 技能中心数据：文件名、说明、是否已落在当前工作区 */
    fun skillStatus(): List<Triple<String, String, Boolean>> {
        val ws = runCatching { sandbox.workspace() }.getOrNull()
        val dir = ws?.let { skills.skillsDir(it) }
        val locals = dir?.listFiles { f -> f.isFile && f.name.endsWith(".md") }?.map { it.name }?.toSet()
            ?: emptySet()
        val extras = locals.filter { name -> SkillLibrary.ENTRIES.none { it.first == name } }
        return SkillLibrary.ENTRIES.map { (name, desc) -> Triple(name, desc, locals.contains(name)) } +
            extras.map { Triple(it, "工作区自定义技能", true) }
    }

    fun forceInjected(): Boolean = runCatching { skills.isForced(sandbox.workspace()) }.getOrDefault(false)

    fun installRemoteSkills(url: String, token: String, force: Boolean): String {
        val ws = runCatching { sandbox.workspace() }.getOrNull()
            ?: return "工作区不可用，无法注入"
        val result = skills.remoteInstall(url, token, ws, force)
        if (result.ok) {
            indexRead = true
            readSkills.add("SKILLS.md")
            _ui.update { it.copy(skillsLoaded = true) }
        }
        return result.message
    }

    fun forceInjectFromBundle(): String = runCatching {
        val count = skills.forceInject(sandbox.workspace())
        indexRead = true
        _ui.update { it.copy(skillsLoaded = true) }
        "强制注入完成：$count 个文件，仅当前工作区生效（${skills.skillsDir(sandbox.workspace()).absolutePath}）"
    }.getOrElse { "强制注入失败：${it.message}" }

    fun disableForceInject(): String = runCatching {
        skills.clearForce(sandbox.workspace())
        "已关闭强制注入，之后缺失的技能会回退到内置基线"
    }.getOrElse { "取消失败：${it.message}" }

    // ---------------- 本地文件注入 ----------------

    /** 从系统文件选择器拿到的 .md/.txt 直接注入到当前工作区的 skills/ */
    fun installSkillFiles(uris: List<Uri>): String {
        if (uris.isEmpty()) return "没有选中文件"
        val ws = runCatching { sandbox.workspace() }.getOrNull() ?: return "工作区不可用"
        val dir = skills.skillsDir(ws).apply { mkdirs() }
        val ok = mutableListOf<String>()
        val failed = mutableListOf<String>()
        uris.forEach { uri ->
            val name = displayName(uri) ?: ("skill-" + System.currentTimeMillis() + ".md")
            val text = runCatching {
                appContext.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            when {
                text == null -> failed.add("$name（读不出来）")
                text.length < 16 -> failed.add("$name（内容太短）")
                text.length > 512 * 1024 -> failed.add("$name（超过 512KB）")
                !text.contains("#") -> failed.add("$name（不是 Markdown）")
                else -> {
                    val target = java.io.File(dir, skills.sanitizeName(name))
                    target.writeText(text)
                    ok.add(target.name)
                }
            }
        }
        if (ok.isNotEmpty()) {
            indexRead = true
            readSkills.add("SKILLS.md")
            _ui.update { it.copy(skillsLoaded = true) }
        }
        return buildString {
            if (ok.isNotEmpty()) append("已注入 ${ok.size} 个技能：").append(ok.joinToString("、"))
            if (failed.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("未注入：").append(failed.joinToString("、"))
            }
            append("\n目录：").append(dir.absolutePath)
        }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val index = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && c.moveToFirst()) c.getString(index) else null
        }
    }.getOrNull()

    /** 项目文件树（最多 200 项），给项目页展开用 */
    fun projectFiles(projectName: String): List<String> {
        val root = runCatching { sandbox.projectsDir() }.getOrElse { return emptyList() }
        val dir = root.listFiles()?.firstOrNull { d ->
            d.isDirectory && (d.name == projectName || runCatching {
                org.json.JSONObject(java.io.File(d, ".pocketforge/project.json").readText()).optString("name") == projectName
            }.getOrDefault(false))
        } ?: return emptyList()
        val out = mutableListOf<String>()
        fun walk(f: java.io.File, prefix: String, depth: Int) {
            if (out.size >= 200 || depth > 4) return
            f.listFiles()?.sortedBy { it.name }?.forEach { child ->
                if (out.size >= 200) return
                if (child.name.startsWith(".") && child.name != ".pocketforge") return@forEach
                val rel = if (prefix.isEmpty()) child.name else prefix + "/" + child.name
                if (child.isDirectory) {
                    out.add(rel + "/")
                    walk(child, rel, depth + 1)
                } else out.add(rel)
            }
        }
        walk(dir, "", 0)
        return out
    }

    /** 有新版本时返回 tag，否则 null */
    fun updateAvailable(): String? = runCatching {
        val r = updater.check()
        if (!r.upToDate) r.release?.tag else null
    }.getOrNull()

    fun lockedDocs(): List<Pair<String, String>> = runCatching {
        val ws = sandbox.workspace()
        DocLocks { ws }.list().map { entry ->
            val scope = when {
                entry.hard -> "硬锁"
                entry.sections.isEmpty() -> "整篇保护"
                else -> "章节：" + entry.sections.joinToString(" / ")
            }
            entry.path to scope
        }
    }.getOrDefault(emptyList())

    fun unlockDoc(path: String): String = runCatching {
        val rel = sandbox.relative(sandbox.resolveWrite(path))
        val ok = DocLocks { sandbox.workspace() }.unlock(rel)
        if (ok) "已解锁 $rel" else "这个文件本来就没上锁"
    }.getOrElse { "解锁失败：${it.message}" }

    // ---------------- 远程更新 ----------------

    /** 给 UI 用的后台执行入口，跑在引擎自己的 IO 作用域 */
    fun onIo(block: suspend () -> Unit) {
        scope.launch { runCatching { block() } }
    }

    fun currentVersion(): String = updater.currentVersion()

    // ---------------- 下载器接管 ----------------

    private val uiPrefs get() = appContext.getSharedPreferences("pf-prefs", Context.MODE_PRIVATE)

    fun downloaderPackage(): String? = updater.downloaderPackage()

    fun useDownloader(): Boolean = uiPrefs.getBoolean("use_downloader", true)

    fun setUseDownloader(on: Boolean) {
        uiPrefs.edit().putBoolean("use_downloader", on).apply()
    }

    fun handoffUpdate(): String = updater.handoffUpdate()

    // ---------------- 生图 ----------------

    // ---------------- 人物设定（写入即锁定） ----------------

    fun persona(key: String = sessionKey): com.pocketforge.ai.data.PersonaStore.Persona? = personas.get(key)

    fun personaSummary(key: String = sessionKey): String? = personas.summary(key)

    /** 只能给还没有设定的对话页写入；已有设定会被拒绝 */
    fun createPersona(
        name: String,
        role: String,
        style: String,
        quirks: String,
        taboo: String,
        raw: String = "",
        key: String = sessionKey,
    ): String = personas.create(key, name, role, style, quirks, taboo, raw)

    // ---------------- 人设包（仓库按需下载，不内置） ----------------

    data class PersonaPack(
        val id: String,
        val name: String,
        val desc: String,
        val files: List<String>,
        val group: String = "",
        val type: String = "main",   // main | extension
        val zip: String = "",
        val extCount: Int = 0,
    )

    data class PersonaPackContent(val name: String, val raw: String, val bytes: Int, val parts: Int = 1)

    @Volatile private var packCache: List<PersonaPack> = emptyList()

    private fun packBases(): List<String> {
        val cfg = configRepo.config.value
        val primary = cfg.personaRepo.ifBlank { "exchangeq/PocketForge-Personas" }
        val legacy = cfg.updateRepo.ifBlank { "exchangeq/PocketForge" }
        return listOf(
            "https://raw.githubusercontent.com/$primary/main",
            "https://raw.githubusercontent.com/$legacy/main/personas",
        ).distinct()
    }

    fun personaPacks(force: Boolean = false): List<PersonaPack> {
        if (!force && packCache.isNotEmpty()) return packCache
        var body: String? = null
        var base = ""
        packBases().forEach { candidate ->
            if (body != null) return@forEach
            val text = runCatching { httpGet(candidate + "/index.json", 20_000) }.getOrNull()
            if (text != null && text.contains("packs")) {
                body = text
                base = candidate
            }
        }
        val raw = body ?: throw IllegalStateException("人设包仓库连不上（检查网络或设置里的仓库名）")
        val arr = JSONObject(raw).optJSONArray("packs") ?: throw IllegalStateException("index.json 格式不对")
        val out = mutableListOf<PersonaPack>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val files = mutableListOf<String>()
            o.optJSONArray("files")?.let { fa -> for (j in 0 until fa.length()) files.add(fa.optString(j)) }
            val single = o.optString("file").ifBlank { o.optString("zip") }
            if (files.isEmpty() && single.isNotBlank()) files.add(single)
            val isArchive = single.endsWith(".zip", true) || single.endsWith(".aist", true)
            val fmt = o.optString("format").ifBlank { if (isArchive) "zip" else "md" }
            val id = o.optString("id").ifBlank { "pack-$i" }
            val type = o.optString("type").ifBlank {
                if (o.optString("name").contains("扩展包")) "extension" else "main"
            }
            out.add(
                PersonaPack(
                    id = id,
                    name = o.optString("name", id),
                    desc = o.optString("desc"),
                    files = files,
                    group = o.optString("group", id.substringBefore('-')),
                    type = type,
                    zip = if (fmt == "zip" || isArchive) single else o.optString("zip"),
                    extCount = o.optInt("extCount", 0),
                )
            )
        }
        packCache = out
        packBaseOverride = base
        return out
    }

    @Volatile private var packBaseOverride: String = ""

    private fun packUrl(path: String): String =
        (packBaseOverride.ifBlank { packBases().first() }).trimEnd('/') + "/" + path.trimStart('/')

    /** AI.md 清单：名称 / 主设定 / 扩展包（可多条） */
    private data class Manifest(val name: String?, val main: String?, val extensions: List<String>)

    private fun parseManifest(text: String?): Manifest {
        if (text.isNullOrBlank()) return Manifest(null, null, emptyList())
        var name: String? = null
        var main: String? = null
        val ext = mutableListOf<String>()
        text.lines().forEach { line ->
            val t = line.trim().removePrefix("-").removePrefix("*").trim()
            val sep = when {
                t.contains('：') -> '：'
                t.contains(':') -> ':'
                else -> null
            } ?: return@forEach
            val key = t.substringBefore(sep).trim().lowercase(Locale.US)
            val value = t.substringAfter(sep).trim().trim('《', '》', '`')
            if (value.isBlank()) return@forEach
            when {
                key.contains("名称") || key == "name" || key.contains("title") -> if (name == null) name = value
                key.contains("主设定") || key == "main" -> if (main == null) main = value
                key.contains("扩展") || key == "ext" || key.contains("extension") -> ext.add(value)
            }
        }
        return Manifest(name, main, ext)
    }

    private fun isExtName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return name.contains("扩展") || lower.contains("extra") || lower.contains("extension") || name.contains("补充")
    }

    private data class ZipPack(val name: String, val parts: List<Pair<String, String>>, val mainCount: Int, val extCount: Int)

    /**
     * 解压整包：
     *  1. 先找 AI.md，按清单决定主设定与扩展包顺序；
     *  2. 清单缺项时按文件名兜底（主设定 / main，扩展包 / extra / extension / 补充）；
     *  3. 清单没列到的 .md 也当扩展追加，不丢内容；
     *  4. AI.md / README / index.json 本身不注入正文。
     */
    private fun unzipMd(bytes: ByteArray): ZipPack {
        val entries = mutableListOf<Pair<String, String>>()
        var total = 0
        java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) {
                    val name = entry.name.replace('\\', '/')
                    val short = name.substringAfterLast('/')
                    val lower = name.lowercase(Locale.US)
                    if (short.startsWith(".") || name.contains("__MACOSX")) continue
                    if (!(lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt"))) continue
                    if (short.equals("index.json", true) || short.equals("README.md", true)) continue
                    val text = zip.readBytes().toString(Charsets.UTF_8)
                    zip.closeEntry()
                    total += text.length
                    require(total <= 2_000_000) { "ZIP 里的文本太多（>2MB），先精简" }
                    entries.add(name to text)
                }
            }
        }
        require(entries.size <= 80) { "ZIP 里文件太多（>80）" }
        val manifestEntry = entries.firstOrNull { it.first.substringAfterLast('/').equals("AI.md", true) }
        val manifest = parseManifest(manifestEntry?.second)
        val content = entries.filterNot { it.first.substringAfterLast('/').equals("AI.md", true) }

        val mainList = when {
            manifest.main != null -> content.filter { it.first.substringAfterLast('/').equals(manifest.main, true) }
            else -> content.filterNot { isExtName(it.first.substringAfterLast('/')) }
        }.ifEmpty { content.filterNot { isExtName(it.first.substringAfterLast('/')) } }

        val extList = mutableListOf<Pair<String, String>>()
        manifest.extensions.forEach { wanted ->
            val hit = content.firstOrNull { it.first.substringAfterLast('/').equals(wanted, true) }
            if (hit != null && hit !in mainList) extList.add(hit)
        }
        content.filter { isExtName(it.first.substringAfterLast('/')) && it !in mainList && it !in extList }
            .forEach { extList.add(it) }

        val leftovers = content.filterNot { it in mainList || it in extList }
        val ordered = mainList + extList + leftovers
        val fallbackName = manifest.name
            ?: content.firstOrNull()?.second?.lineSequence()?.firstOrNull { it.trim().startsWith("#") }
                ?.trim()?.trimStart('#')?.trim()
            ?: "ZIP 人设包"
        return ZipPack(fallbackName, ordered, mainList.size, extList.size)
    }

    /**
     * 下载一个人设包：
     *  - zip 优先：下载整包 → 解压 → AI.md 决定主设定与扩展包顺序；
     *  - 旧格式：files 数组里的 md 直接拼接，并自动带上同 group 的扩展包；
     *  - // 注释行在合并时统一剔除。
     */
    fun fetchPersonaPack(id: String): PersonaPackContent {
        val all = personaPacks()
        val pack = all.firstOrNull { it.id == id } ?: throw IllegalStateException("没找到人设包：$id")
        require(pack.type != "extension") { "「${pack.name}」是扩展包，请选对应主包，主包会自动合并扩展包" }

        if (pack.zip.isNotBlank()) {
            val bytes = httpGetBytes(packUrl(pack.zip), 90_000)
            val fromZip = unzipMd(bytes)
            require(fromZip.parts.isNotEmpty()) { "ZIP 里没找到可用的 .md 设定" }
            val merged = mergeParts(fromZip.parts)
            val label = if (fromZip.extCount > 0) "${pack.name} · 含 ${fromZip.extCount} 个扩展包" else pack.name
            return PersonaPackContent(label, merged, merged.length, fromZip.parts.size)
        }

        val extensions = all.filter { it.type == "extension" && (it.group == pack.group || it.group == pack.id) }
        val parts = mutableListOf<Pair<String, String>>()
        pack.files.forEach { name -> parts.add(name to httpGet(packUrl(name), 30_000)) }
        extensions.sortedBy { it.name }.forEach { ext ->
            ext.files.forEach { name -> parts.add(ext.name to httpGet(packUrl(name), 30_000)) }
        }
        val merged = mergeParts(parts)
        return PersonaPackContent(pack.name, merged, merged.length, parts.size)
    }

    /** 从本地 ZIP 导入：界面选中 .zip，直接解压解析 AI.md */
    fun importPersonaZip(uri: Uri): PersonaPackContent {
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("打不开这个 ZIP")
        val bytes = input.use { it.readBytes() }
        require(bytes.size <= 12 * 1024 * 1024) { "ZIP 超过 12MB，先精简一下" }
        val pack = unzipMd(bytes)
        require(pack.parts.isNotEmpty()) { "ZIP 里没找到 .md 设定文件" }
        val merged = mergeParts(pack.parts)
        return PersonaPackContent(pack.name, merged, merged.length, pack.parts.size)
    }

    private fun mergeParts(parts: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        parts.forEachIndexed { index, (name, text) ->
            val cleaned = cleanPersonaText(text)
            if (cleaned.length < 8) return@forEachIndexed
            if (sb.isNotEmpty()) sb.append("\n\n---\n\n")
            if (index > 0) sb.append("## 扩展包：").append(name.substringAfterLast('/').substringBeforeLast('.')).append("\n\n")
            sb.append(cleaned)
            if (sb.length > 16000) return sb.toString().take(16000)
        }
        val merged = sb.toString().trim()
        require(merged.length > 32) { "内容太短，可能文件是空的" }
        return if (merged.length > 16000) merged.take(16000) else merged
    }

    /** 剔除 // 注释行与零宽字符，保留 Markdown 结构 */
    private fun cleanPersonaText(text: String): String =
        text.lines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
            .replace("\uFEFF", "")
            .trim()

    private fun httpGetBytes(url: String, timeoutMs: Int): ByteArray {
        val candidates = mutableListOf(url)
        // GitHub raw 在国内经常抽风：自动换 jsDelivr 镜像再试一次
        if (url.contains("raw.githubusercontent.com/")) {
            val rest = url.substringAfter("raw.githubusercontent.com/")
            val parts = rest.split("/", limit = 4)
            if (parts.size == 4) {
                val owner = parts[0]; val repo = parts[1]; val branch = parts[2]; val path = parts[3]
                candidates.add("https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path")
                candidates.add("https://fastly.jsdelivr.net/gh/$owner/$repo@$branch/$path")
            }
        }
        var lastError = ""
        for (candidate in candidates) {
            var conn: java.net.HttpURLConnection? = null
            try {
                conn = java.net.URL(candidate).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 12_000
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "PocketForge/1.16 (Android)")
                conn.setRequestProperty("Accept", "*/*")
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                return conn.inputStream.use { it.readBytes() }
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                runCatching { conn?.disconnect() }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        throw IllegalStateException("下载失败（raw + CDN 都不通）：$lastError")
    }

    private fun httpGet(url: String, timeoutMs: Int): String = httpGetBytes(url, timeoutMs).toString(Charsets.UTF_8)

    fun imageDir(): File = File(runCatching { sandbox.workspace() }.getOrElse { appContext.filesDir }, "assets/images")

    fun gallery(): List<com.pocketforge.ai.core.ImageClient.ImageMeta> =
        com.pocketforge.ai.core.ImageClient().meta(imageDir()).sortedByDescending { it.time }

    fun deleteImage(path: String): String = runCatching {
        val file = File(path)
        if (!file.exists()) return "文件不在了"
        val ok = file.delete()
        val meta = File(imageDir(), "meta.jsonl")
        if (meta.exists()) {
            val lines = meta.readLines().filterNot { runCatching { JSONObject(it).optString("name") == file.name }.getOrDefault(false) }
            meta.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n")
        }
        if (ok) "已删除 " + file.name else "删除失败"
    }.getOrElse { "删除失败：" + it.message }

    /** 生图：免费 Pollinations 不需要 Key；OpenAI 兼容通道才校验 Key */
    fun generateImage(prompt: String, size: String, model: String = ""): String = runCatching {
        if (_ui.value.busy) return "正在跑任务，等这轮结束再画"
        val cfg = configRepo.config.value
        val provider = cfg.imageProvider.ifBlank { "pollinations" }
        if (provider != "pollinations" && cfg.apiKey.isBlank()) {
            return "选了 OpenAI 兼容通道，但还没配置 API Key；想免费用图就把「生图通道」切回 Pollinations"
        }
        val outDir = imageDir().apply { mkdirs() }
        _ui.update { it.copy(messages = it.messages + MsgUi(newId(), "user", "画图：" + prompt), busy = true) }
        val useCfg = if (model.isBlank()) cfg else cfg.copy(imageModel = model)
        val res = com.pocketforge.ai.core.ImageClient().generate(
            useCfg, prompt, size.ifBlank { cfg.imageSize.ifBlank { "1024x1024" } }, 1, outDir,
        )
        val abs = res.files.first().absolutePath
        _ui.update { st ->
            st.copy(
                busy = false,
                messages = st.messages + MsgUi(newId(), "assistant", res.message, imagePath = abs),
            )
        }
        res.message
    }.getOrElse {
        _ui.update { st -> st.copy(busy = false) }
        "生图失败：" + it.message
    }

    /** 会话导出为 Markdown，落在工作区 exports/ */
    fun exportSession(): String = runCatching {
        val ws = sandbox.workspace()
        val dir = File(ws, "exports").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val file = File(dir, "chat-" + stamp + ".md")
        val md = StringBuilder()
        md.appendLine("# PocketForge 会话记录").appendLine()
        md.appendLine("- 导出时间：" + stamp)
        md.appendLine("- 模型：" + configRepo.config.value.model)
        md.appendLine("- 消息数：" + history.size).appendLine()
        history.forEach { m ->
            when (m.role) {
                "user" -> md.appendLine("## 用户").appendLine().appendLine(m.content.orEmpty()).appendLine()
                "assistant" -> {
                    md.appendLine("## 助手").appendLine()
                    m.toolCalls?.forEach { tc ->
                        md.appendLine("- 工具 `" + tc.name + "` " + tc.arguments.take(160))
                    }
                    if (!m.content.isNullOrBlank()) md.appendLine().appendLine(m.content)
                    md.appendLine()
                }
                "tool" -> md.appendLine("- 工具结果：" + m.content.orEmpty().lines().firstOrNull().orEmpty().take(200))
            }
        }
        file.writeText(md.toString())
        "已导出：exports/" + file.name + "（" + md.length + " 字符）"
    }.getOrElse { "导出失败：" + it.message }

    /** 写出一份可分享的完整会话 JSON（含人物设定快照）。 */
    fun exportSessionJsonFile(): File {
        val dir = File(appContext.getExternalFilesDir(null) ?: sandbox.workspace(), "exports").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val file = File(dir, "chat-$stamp.json")
        file.writeText(
            ChatTransfer.encode(
                title = sessionStore.title(sessionKey, if (sessionKey == "main") "主对话" else sessionKey),
                persona = personas.get(sessionKey),
                messages = history,
                model = configRepo.config.value.model,
            )
        )
        return file
    }

    /** 导出完整会话 JSON，可被 PersonaChat / PocketForge 再导入。 */
    fun exportSessionJson(): String = runCatching {
        val file = exportSessionJsonFile()
        "已导出：${file.name}（${history.count { it.role == "user" || it.role == "assistant" }} 条消息）"
    }.getOrElse { "导出失败：" + (it.message ?: "未知错误") }

    /** 从 JSON / JSONL 导入一个会话页，并恢复人物设定快照。 */
    fun importSession(uri: Uri): String = try {
        val raw = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: throw IllegalStateException("读不到文件")
        val data = ChatTransfer.decode(raw)
        sessionStore.save(sessionKey, history)
        val key = "chat-" + System.currentTimeMillis().toString(36) + "-" + (0..999).random()
        sessionStore.save(key, data.messages)
        sessionStore.setTitle(key, data.title)
        runCatching {
            personas.create(
                key,
                name = data.name,
                role = data.role.ifBlank { "导入角色" },
                style = data.style.ifBlank { "保持原角色语气" },
                quirks = data.quirks,
                taboo = data.taboo,
                raw = data.raw,
            )
        }
        switchSession(key)
        "已导入：${data.name} · ${data.messages.size} 条消息"
    } catch (t: Throwable) {
        "导入失败：" + (t.message ?: "格式不支持")
    }

    /** 存储占用概览 */
    fun storageUsage(): String = runCatching {
        fun size(f: File): Long = if (!f.exists()) 0 else if (f.isFile) f.length() else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        fun mb(v: Long) = String.format("%.1fMB", v / 1048576.0)
        val ws = sandbox.workspace()
        val data = File(appContext.filesDir, "sessions")
        val cache = appContext.cacheDir
        "工作区 " + mb(size(ws)) + " · 会话 " + mb(size(data)) + " · 缓存 " + mb(size(cache))
    }.getOrElse { "统计失败：" + it.message }

    /** 清理缓存（保留 update 目录里的安装包） */
    fun clearCache(): String = runCatching {
        val cache = appContext.cacheDir
        var freed = 0L
        cache.listFiles()?.forEach { child ->
            if (child.name == "update") return@forEach
            freed += if (child.isDirectory) child.walkTopDown().filter { it.isFile }.sumOf { it.length() } else child.length()
            if (child.isDirectory) child.deleteRecursively() else child.delete()
        }
        "已清理缓存 " + String.format("%.1fMB", freed / 1048576.0)
    }.getOrElse { "清理失败：" + it.message }

    fun checkUpdate(): String {
        val r = updater.check()
        val rel = r.release
        return buildString {
            append(r.message)
            if (rel != null) {
                append("\napk：${rel.apkSize / 1048576}MB · ${rel.tag}\n${rel.htmlUrl}")
                if (rel.notes.isNotBlank()) append("\n\n" + rel.notes.take(500))
            }
        }
    }

    fun downloadAndInstallUpdate(onProgress: (Int, String) -> Unit): String = runCatching {
        val pkg = updater.downloaderPackage()
        if (pkg != null && useDownloader()) return@runCatching updater.handoffUpdate()
        val file = updater.download { percent, text -> onProgress(percent, text) }
        updater.verify(file)?.let { return@runCatching "校验未通过：$it" }
        updater.install(file)
    }.getOrElse { "更新失败：${it.message}" }

    fun termuxTest(): String {
        val outcome = com.pocketforge.ai.termux.SshClient.test(configRepo.config.value)
        if (outcome.hostKeyLearned && outcome.fingerprint.isNotBlank()) {
            configRepo.save(configRepo.config.value.copy(termuxHostKey = outcome.fingerprint))
        }
        return outcome.message
    }

    fun trustNewHostKey(): String {
        configRepo.save(configRepo.config.value.copy(termuxHostKey = ""))
        return "已清除记录的主机指纹，下次连接会重新学习"
    }

    fun createProject(name: String, type: String, engine: String, scale: String = "standard"): ToolResult {
        // 用户手动点「新建」＝已确认意图，这里补记技能读取，避免闸门把骨架拦在半路
        indexRead = true
        readSkills.add("SKILLS.md")
        readSkills.add(runCatching { skills.skillFor(type) }.getOrDefault("game-dev.md"))
        _ui.update { it.copy(skillsLoaded = true) }
        val args = JSONObject()
            .put("name", name)
            .put("type", type)
            .put("engine", engine)
            .put("scale", scale)
            .toString()
        val result = tools.dispatch("project_new", args)
        if (result.ok) openProjectChat(name)
        return result
    }

    /** 一个项目一个对话页：进入或新建 project-<slug> 会话 */
    fun openProjectChat(name: String): String {
        val key = "project-" + slugOf(name)
        if (!sessionStore.exists(key)) {
            sessionStore.setTitle(key, name)
            if (key == sessionKey) return key
            sessionStore.save(sessionKey, history)
            sessionKey = key
            history.clear()
            readSkills.clear()
            indexRead = false
            _ui.value = UiState(projectName = name, sessionTitle = name)
            return key
        }
        switchSession(key)
        return key
    }

    /** 撤回上一轮用户消息：把它从历史里摘掉并返回文本，供输入框修改后重发 */
    fun rewindLastTurn(): String {
        val idx = history.indexOfLast { it.role == "user" }
        if (idx < 0) return ""
        val text = history[idx].content.orEmpty()
        while (history.size > idx) history.removeAt(history.size - 1)
        val visible = history
            .filter { it.role == "user" || (it.role == "assistant" && !it.content.isNullOrBlank()) }
            .map { MsgUi(newId(), it.role, it.content.orEmpty()) }
        _ui.update { it.copy(messages = visible, plan = it.plan, busy = false) }
        sessionStore.save(sessionKey, history)
        return text
    }

    /** 导入用户文档到当前工作区 docs/inbox/，供 AI 读取 */
    fun importDocuments(uris: List<Uri>): String {
        if (uris.isEmpty()) return "没有选中文件"
        val ws = runCatching { sandbox.workspace() }.getOrNull() ?: return "工作区不可用"
        val dir = java.io.File(ws, "docs/inbox").apply { mkdirs() }
        val ok = mutableListOf<String>()
        val bad = mutableListOf<String>()
        uris.forEach { uri ->
            val name = displayName(uri) ?: ("doc-" + System.currentTimeMillis() + ".txt")
            val text = runCatching {
                appContext.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            when {
                text == null -> bad.add("$name（读不出来）")
                text.length > 4 * 1024 * 1024 -> bad.add("$name（超过 4MB）")
                else -> { java.io.File(dir, name).writeText(text); ok.add(name) }
            }
        }
        return buildString {
            if (ok.isNotEmpty()) append("已导入 ${ok.size} 份文档到 docs/inbox：").append(ok.joinToString("、"))
            if (bad.isNotEmpty()) append("\n未导入：").append(bad.joinToString("、"))
            append("\n提示 AI：先读 docs/inbox 再动笔。")
        }
    }

    // ---------------- 主循环 ----------------

    private suspend fun runLoop() {
        val config = configRepo.config.value
        // 系统提示每轮只拼一次（读文件 + 拼技能列表很贵），循环内复用
        val systemMsg = ChatMessage(role = "system", content = systemPrompt(config))
        val maxRounds = config.maxSteps.coerceIn(1, 60)
        var round = 0
        while (round < maxRounds) {
            if (stopRequested) break
            round++
            val messageId = newId()
            _ui.update { it.copy(messages = it.messages + MsgUi(messageId, "assistant", streaming = true)) }

            var failure: String? = null
            var content = ""
            var toolCalls: List<ToolCall> = emptyList()
            var attempt = 0
            var effConfig = config

            while (true) {
                if (stopRequested) break
                attempt++
                val buffer = StringBuilder()
                val pending = sortedMapOf<Int, PendingCall>()
                failure = null

                // 看门狗：单轮最多 ROUND_TIMEOUT_MS，超时直接掐断连接，避免 UI 永远停在「生成中」
                val timedOut = AtomicBoolean(false)
                val watchdog = scope.launch {
                    delay(ROUND_TIMEOUT_MS)
                    timedOut.set(true)
                    runCatching { client.cancel() }
                }
                client.chat(effConfig, buildMessages(systemMsg), tools.schemas) { event ->
                    when (event) {
                        is AiEvent.Delta -> {
                            buffer.append(event.text)
                            updateText(messageId, buffer.toString())
                        }
                        is AiEvent.ToolDelta -> {
                            val call = pending.getOrPut(event.index) { PendingCall() }
                            event.id?.takeIf { it.isNotBlank() }?.let { call.id = it }
                            event.name?.takeIf { it.isNotBlank() }?.let { call.name = it }
                            event.args?.takeIf { it.isNotEmpty() }?.let { call.args.append(it) }
                        }
                        is AiEvent.Failed -> failure = event.message
                        AiEvent.Done -> Unit
                    }
                }
                watchdog.cancel()
                if (stopRequested) break
                if (timedOut.get()) {
                    failure = "本轮请求超过 ${ROUND_TIMEOUT_MS / 1000}s 没有响应，已中止。可拆小目标后重试。"
                }

                content = buffer.toString()
                toolCalls = pending.values
                    .filter { it.name.isNotBlank() }
                    .map {
                        ToolCall(
                            id = it.id.ifBlank { newId() },
                            name = it.name,
                            arguments = it.args.toString().ifBlank { "{}" },
                        )
                    }

                val httpStatus = failure?.let {
                    Regex("HTTP\\s*(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull()
                }
                // 400 / 401 / 403 / 404 / 422 是请求本身或凭证问题，重试不会自愈，直接抛给用户
                val permanentHttp = httpStatus != null && httpStatus in setOf(400, 401, 403, 404, 422)
                val transient = !permanentHttp && failure != null && (
                    failure.contains("429") ||
                        failure.contains("rate limit", true) ||
                        failure.contains("TPM", true) ||
                        failure.contains("too many", true) ||
                        failure.contains("timeout", true) ||
                        failure.contains("timed out", true) ||
                        failure.contains("超时") ||
                        failure.contains("中断")
                    )
                val rateLimited = failure != null &&
                    (failure.contains("429") || failure.contains("TPM", true) || failure.contains("rate limit", true))
                if (rateLimited) {
                    // 限流时直接把单次额度砍半，给下一轮留出配额
                    effConfig = effConfig.copy(maxTokens = (effConfig.maxTokens / 2).coerceAtLeast(1024))
                }
                if (transient && attempt <= 2 && content.isBlank() && toolCalls.isEmpty()) {
                    updateText(messageId, "上游限流/超时，${6 * attempt} 秒后自动重试…")
                    delay(6000L * attempt)
                    continue
                }
                break
            }

            bumpUsage(systemMsg.content.orEmpty().length + history.sumOf { it.content?.length ?: 0 }, content.length)

            if (stopRequested) break
            if (toolCalls.isEmpty() && content.isBlank() && attempt <= 2 && failure == null) {
                // 上游偶发空响应：短暂等待后再请求一次，别直接把错误甩给用户
                updateText(messageId, "上游返回空内容，${3 * attempt} 秒后重试…")
                delay(3000L * attempt)
                continue
            }

            if (toolCalls.isEmpty() && content.isBlank()) {
                val friendly = when {
                    failure == null -> "模型这轮没有返回任何内容。可以把目标拆小一点，或到设置里点「测试连接」看通道是否正常。"
                    failure?.contains("429") == true || failure?.contains("TPM", true) == true ->
                        "上游限流（429 Cluster TPM）：这条通道每分钟 token 额度用完了。等 1–2 分钟再发，或在设置里换模型 / 调低 max_tokens 与推理强度。"
                    failure?.contains("reasoning_effort", true) == true || failure?.contains("reasoning", true) == true ->
                        "请求被上游拒绝：当前模型不接受这个推理强度参数。到设置把「推理强度」改成 关 / 低 / 高 后再试。"
                    else -> failure ?: "模型这轮没有返回任何内容。"
                }
                throw IllegalStateException(friendly)
            }

            history.add(ChatMessage(role = "assistant", content = content, toolCalls = toolCalls))
            finishMessage(messageId, content, failure, toolCalls.size)

            if (toolCalls.isEmpty()) break

            toolCalls.forEach { call ->
                if (stopRequested) return@forEach
                val stepId = call.id
                val label = ToolRegistry.label(call.name)
                val shortArgs = prettyArgs(call.arguments)
                upsertStep(messageId, StepUi(stepId, label, shortArgs))

                val result = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    tools.dispatch(call.name, call.arguments)
                }
                noteProgress(label, result.ok, result.summary)
                if (result.ok && result.payload.startsWith("image=")) {
                    val abs = result.payload.removePrefix("image=")
                    _ui.update { st ->
                        st.copy(messages = st.messages.map { m -> if (m.id == messageId) m.copy(imagePath = abs) else m })
                    }
                }

                upsertStep(
                    messageId,
                    StepUi(
                        id = stepId,
                        title = label,
                        args = shortArgs,
                        status = if (result.ok) StepStatus.OK else StepStatus.FAILED,
                        output = buildString {
                            appendLine(result.summary)
                            if (result.payload.isNotBlank()) append(result.payload.take(3000))
                        }.trim(),
                    )
                )
                history.add(
                    ChatMessage(role = "tool", toolCallId = call.id, content = result.forModel())
                )
                sessionStore.save(sessionKey, history)
            }
        }
    }

    private fun buildMessages(system: ChatMessage): List<ChatMessage> {
        trimHistory()
        return listOf(system) + history
    }

    /**
     * 上下文裁剪：上游对 tool 消息有严格顺序要求，
     * 窗口起点绝不能落在 tool 消息上，否则会 400。
     */
    private fun trimHistory(limit: Int = 60) {
        if (history.isEmpty()) return
        var start = if (history.size <= limit) 0 else history.size - limit
        while (start < history.size && history[start].role == "tool") start++
        if (start >= history.size) {
            history.clear()
            return
        }
        if (start > 0) history.subList(0, start).clear()
    }

    private fun systemPrompt(config: AppConfig): String = buildString {
        appendLine("你是 PocketForge —— 运行在 Android 手机上的项目代理，把用户的想法落成真实文件与可交付项目。")
        appendLine("工作区：${workspacePath()}（写入只允许在这里）")
        appendLine("可读范围：工作区 + 手机公共存储根目录（/storage/emulated/0），系统分区与其他应用数据一律不可访问。")
        appendLine("可用技能：${SkillLibrary.ENTRIES.joinToString("、") { it.first }}")
        appendLine()
        appendLine("## 硬性规则（违反即视为失败）")
        appendLine("1. 任何新项目 / 新目录 / 新文件之前，必须先 skills_index → skill_read(类型技能：game-dev / writing / app-dev) → skill_read(boundaries.md) → skill_read(project-progress.md)；写代码再加读 syntax-kotlin.md。缺 boundaries.md 的 skill_read，工具层会直接拒绝写入。")
        appendLine("2. 只允许写工作区；读取可以覆盖公共存储根目录，但绝不修改。")
        appendLine("3. 不要臆造文件、目录、命令或 API；不确定就先 fs_list / fs_read 确认。")
        appendLine("4. 开工前用 plan_set 汇报分步计划；一次只推进一个可验证的小步骤，写完后立刻自检。")
        appendLine("5. 任何交付都按 quality-output.md 自检：不留 TODO / 省略号 / 空实现，不写填充句，命名与数值前后一致；交付先给结论，再给依据，最后给下一步。")
        append(projectBrief())
        appendLine()
        appendLine("7. 出图统一走 image_generate（按 image-generation.md：主体+动作+场景+镜头+光线+风格+色彩+构图）；用户点名「图里有 N 个 X」时先核对数量再展示，工具没成功不许说画好了。")
        appendLine("20. 生图默认走免费 Pollinations 通道（flux），不要因为用户没配 Key 就说不能画；只有用户自己在设置里切到 OpenAI 兼容通道时才需要 Key。")
        appendLine("21. 出现网络错误先按 network-stability.md 分型：429 退避、401/403 查 Key、404 查地址与模型名，不要一律说成模型故障。")
        appendLine("6. 用户消息里出现 `【附件：文件名】` 或让你读工作区 docs/ 下的文件时，按 document-ingest.md 处理：先建事实清单，再动笔；不擅自改写用户原文里的数字与称谓。")
        appendLine("5. 删除一律用 fs_delete（默认进 .trash 回收站）。")
        appendLine("6. 回复用中文：先给结论，再列「改了哪些文件」，最后给「下一步」。不要输出 API Key 或任何密钥。")
        appendLine("7. 游戏项目只做纯前端/纯代码能跑通的方案（如 HTML5/Godot 工程文件/纯 Kotlin 逻辑），不要声称能在这里编译 APK。")
        appendLine("8. 回答要完整：结论 → 关键点（分条，必要时用表格）→ 文件清单 → 下一步。禁止半截话、禁止把过程塞成一大段，也不要只丢一句「已完成」。")
        appendLine("9. 排版用标准 Markdown（标题、列表、表格、代码块）；不要在正文里堆 ** 星号做装饰。")
        appendLine("10. 技能可以扩展：缺规范时用 skill_install 从远端 .md 或 skills-index.json 注入到当前工作区，注入后读一遍再用。")
        when (config.reasoningEffort) {
            "off" -> appendLine("12. 推理强度=关：直接给结论和动作，不写内心推演。")
            "low" -> appendLine("12. 推理强度=低：先做最直接的方案，不比较备选。")
            "high", "max" -> appendLine("12. 推理强度=高：动手前先列 2~3 个方案并选一个，写完后自检两次（结构 + 事实），再给结论。")
            else -> appendLine("12. 推理强度=中：动手前花一句话说明思路，写完自检一次。")
        }
        appendLine("13. 长文本没有上限，但单次工具调用有 4MB 上限：长文件按「分卷 append」写，每卷 ≤ 300 行，写完读回尾部校验，禁止一次硬塞。")
        appendLine("14. 文档锁：定稿的设定/章节可先 doc_lock（soft 默认，hard 全禁写）。写入被锁文件会被工具层拒绝，除非用户明确要求解锁。")
        appendLine("15. 技能库很大（49 份），按需读，不要全读；读哪份由项目类型决定。")
        appendLine("18. 生成内容按 content-quality.md 自检：完整、具体、有据、去 AI 味；不许用占位符冒充成品。")
        appendLine("19. 用户导入的文档在 docs/inbox/（项目页「导入文档」写入）：动笔前先 fs_list + fs_read，引用要标来源，缺页就问，不猜。")
        appendLine("16. 找文件用 fs_search（先文件名，再 content=true）；不要自己遍历猜测路径。")
        appendLine("17. 只有用户明确要求时才调 update_check / update_install；安装包必须是本应用签名，校验不通过就停。")
        if (config.allowShell) {
            appendLine("11. Termux 可用：termux_exec 能跑 shell（只允许在 Termux 自己的目录里操作，破坏性命令会被拦截）。需要环境信息时先用 termux_status 或 pkg list-installed 之类只读命令。")
        } else {
            appendLine("11. Termux 目前关闭（allowShell=false）：不要声称已经执行 shell，需要时让用户去设置页打开。")
        }
        if (config.skillsGate) {
            appendLine("8. 技能闸门已开启：没读完技能说明时，写文件会被工具层直接拒绝。")
        }
        personas.get(sessionKey)?.let { persona ->
            appendLine()
            append(persona.block())
        }
        if (config.systemExtra.isNotBlank()) {
            appendLine()
            appendLine("## 用户附加要求")
            appendLine(config.systemExtra.trim())
        }
    }

    // ---------------- UI 更新 ----------------

    private fun updateText(messageId: String, text: String) {
        // 流式输出按 ~55ms 节流，避免每 token 都触发重组导致卡顿
        val now = System.currentTimeMillis()
        if (now - lastTextEmit < 55) return
        lastTextEmit = now
        _ui.update { state ->
            state.copy(messages = state.messages.map { msg ->
                if (msg.id == messageId) msg.copy(text = text) else msg
            })
        }
    }

    private fun finishMessage(messageId: String, text: String, failure: String?, toolCount: Int) {
        _ui.update { state ->
            state.copy(messages = state.messages.map { msg ->
                if (msg.id == messageId) {
                    val fallback = if (toolCount > 0) {
                        "已执行 $toolCount 项操作，结果见上方步骤卡片。"
                    } else {
                        "本轮没有文本输出。"
                    }
                    msg.copy(
                        text = text.ifBlank { fallback },
                        streaming = false,
                        error = failure,
                    )
                } else {
                    msg
                }
            })
        }
    }

    private fun upsertStep(messageId: String, step: StepUi) {
        _ui.update { state ->
            state.copy(messages = state.messages.map { msg ->
                if (msg.id != messageId) return@map msg
                val index = msg.steps.indexOfFirst { it.id == step.id }
                val steps = if (index >= 0) {
                    msg.steps.toMutableList().also { it[index] = step }
                } else {
                    msg.steps + step
                }
                msg.copy(steps = steps)
            })
        }
    }

    // ---------------- 杂项 ----------------

    private fun restoreSession() {
        val restored = sessionStore.load(sessionKey)
        if (restored.isEmpty()) return
        history.addAll(restored)
        trimHistory()
        val visible = restored
            .filter { it.role == "user" || (it.role == "assistant" && !it.content.isNullOrBlank()) }
            .map { MsgUi(newId(), it.role, it.content.orEmpty()) }
        val title = sessionStore.title(sessionKey, if (sessionKey == "main") "主对话" else sessionKey)
        noRecall = noRecallMap().optBoolean(sessionKey, false)
        _ui.update { it.copy(messages = visible, sessionTitle = title, projectName = title, noRecall = noRecallMap().optBoolean(sessionKey, false)) }
    }

    private fun prettyArgs(raw: String): String {
        if (raw.isBlank()) return "{}"
        return runCatching { JSONObject(raw).toString(2) }.getOrElse { raw.take(400) }
    }

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(10)

    private class PendingCall {
        var id: String = ""
        var name: String = ""
        val args = StringBuilder()
    }
}
