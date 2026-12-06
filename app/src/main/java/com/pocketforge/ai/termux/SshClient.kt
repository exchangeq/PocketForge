package com.pocketforge.ai.termux

import android.util.Base64
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import com.pocketforge.ai.data.AppConfig
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Properties

/**
 * Termux 桥接：SSH 连本机（或局域网）Termux 的 sshd，默认 `127.0.0.1:8022`。
 *
 * 稳定性设计（对标移动端长连接对话体验）：
 *  1. 连接池：一条 Session 复用 `REUSE_MS`；复用前先 keepalive 探活，再开一条
 *     `echo pf-alive` 轻量通道做真实探测，半开连接直接丢弃重建，绝不把坏会话交出去。
 *  2. 心跳：`ServerAliveInterval` 10s + `ServerAliveCountMax` 6，锁屏 / 切后台 / 弱网不易被静默掐断。
 *  3. 不设套接字空闲读超时：长命令静默期不会被 socket timeout 误杀，超时只由通道截止时间控制。
 *  4. 认证兼容：publickey / password / keyboard-interactive 同时支持；UserInfo 同时实现
 *     UIKeyboardInteractive，覆盖 Termux sshd 各种认证编排。
 *  5. 失败自愈：瞬时网络错误按退避重试；认证 / 指纹 / 私钥这类确定性错误立即失败、不盲重试；
 *     坏 Session 立刻丢弃，超时只结束当前通道，不污染缓存连接。
 *  6. TOFU 指纹校验：首次学习指纹，之后指纹不符拒绝连接并提示中间人风险。
 */
object SshClient {

    private const val MAX_OUTPUT = 24_000
    private const val REUSE_MS = 90_000L
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val ALIVE_INTERVAL_MS = 10_000
    private const val ALIVE_COUNT_MAX = 6
    private const val CHANNEL_CONNECT_MS = 6_000
    private const val PROBE_TIMEOUT_MS = 4_000
    private const val POLL_INTERVAL_MS = 20L
    private const val EXEC_RETRIES = 3
    private const val CONNECT_RETRIES = 2

    data class Outcome(
        val ok: Boolean,
        val message: String,
        val exit: Int = -1,
        val fingerprint: String = "",
        val hostKeyLearned: Boolean = false,
        val latencyMs: Long = -1,
        /** 本次是否复用了缓存连接（复用则省去握手耗时） */
        val reused: Boolean = false,
        /** 实际命中的认证方式：publickey / password / keyboard-interactive */
        val authMethod: String = "",
    )

    private val lock = Any()
    private var cached: Session? = null
    private var cachedFingerprint: String = ""
    private var cachedAt: Long = 0
    private var cachedSig: String = ""
    private var cachedAuth: String = ""

    private val BLOCKED = listOf(
        "rm -rf /", "rm -rf /*", "rm -fr /", "mkfs", "dd if=/dev/zero of=/dev",
        "reboot", "shutdown", ":(){", "pm uninstall", "pm clear",
        "> /system", "chmod -R 777 /", "mount -o remount", "su ", "sudo ",
    )

    fun blockedReason(command: String): String? {
        val normalized = command.trim().lowercase().replace(Regex("\\s+"), " ")
        if (normalized.isEmpty()) return "命令为空"
        BLOCKED.firstOrNull { normalized.contains(it) }?.let {
            return "命令包含高风险片段「$it」，已拦截（只允许在 Termux 自己的目录里干活）"
        }
        return null
    }

    /** 连通性自检：跑一条 `echo pf-ok`，回包即视为可达 */
    fun test(cfg: AppConfig): Outcome {
        validate(cfg)?.let { return Outcome(false, it) }
        return try {
            val started = System.currentTimeMillis()
            val open = openWithRetry(cfg)
            val result = runChannel(open.session, "echo pf-ok", 8_000)
            val reply = result.out.trim()
            val latency = System.currentTimeMillis() - started
            Outcome(
                ok = reply.contains("pf-ok"),
                message = "连接成功 · ${cfg.termuxUser}@${cfg.termuxHost}:${cfg.termuxPort} · " +
                    "${latency}ms · 认证 ${open.auth} · 指纹 ${open.fingerprint}" +
                    if (open.reused) "（连接已复用，后续更快）" else "",
                exit = if (reply.contains("pf-ok")) 0 else -1,
                fingerprint = open.fingerprint,
                hostKeyLearned = open.learned,
                latencyMs = latency,
                reused = open.reused,
                authMethod = open.auth,
            )
        } catch (t: Throwable) {
            Outcome(false, "连接失败：${describe(t)}")
        }
    }

    /** 在 Termux 执行一条命令；超时只结束本次通道，缓存连接留待探活后复用 */
    fun exec(cfg: AppConfig, command: String, timeoutMs: Int = 30_000): Outcome {
        validate(cfg)?.let { return Outcome(false, it) }
        blockedReason(command)?.let { return Outcome(false, it) }

        synchronized(lock) {
            var lastError = ""
            var lastOutcome: Outcome? = null

            repeat(EXEC_RETRIES) { attempt ->
                val started = System.currentTimeMillis()
                var open: OpenResult? = null
                try {
                    open = openWithRetry(cfg)
                    // 默认回到 Termux 家目录，避免落在 sshd 的启动目录里
                    val result = runChannel(
                        open.session,
                        "cd ~ 2>/dev/null; $command",
                        timeoutMs.coerceIn(2_000, 120_000),
                    )

                    val merged = buildString {
                        append(result.out)
                        if (result.err.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append("[stderr] ").append(result.err)
                        }
                        if (isEmpty()) append("(无输出)")
                    }.take(MAX_OUTPUT)

                    lastOutcome = Outcome(
                        ok = !result.timedOut && result.exit == 0,
                        message = if (result.timedOut) "执行超时（${timeoutMs / 1000}s），已断开\n$merged" else merged,
                        exit = result.exit,
                        fingerprint = open.fingerprint,
                        hostKeyLearned = open.learned,
                        latencyMs = System.currentTimeMillis() - started,
                        reused = open.reused,
                        authMethod = open.auth,
                    )
                    return lastOutcome!!
                } catch (t: Throwable) {
                    lastError = describe(t)
                    runCatching { open?.session?.disconnect() }
                    dropCache()
                    // 认证 / 指纹 / 私钥这类确定性错误不重试，直接返回明确提示
                    if (isFatalAuth(t)) return Outcome(false, "SSH 执行失败：$lastError")
                    if (attempt < EXEC_RETRIES - 1) Thread.sleep(400L * (attempt + 1))
                }
            }
            return lastOutcome ?: Outcome(false, "SSH 执行失败（已重试 $EXEC_RETRIES 次）：$lastError")
        }
    }

    fun dropCache() {
        synchronized(lock) {
            runCatching { cached?.disconnect() }
            cached = null
            cachedAt = 0
            cachedSig = ""
            cachedAuth = ""
            cachedFingerprint = ""
        }
    }

    private fun validate(cfg: AppConfig): String? = when {
        cfg.termuxHost.isBlank() -> "Termux 主机地址为空"
        cfg.termuxUser.isBlank() -> "Termux 用户名未填（在 Termux 里执行 whoami 可查到，形如 u0_a123）"
        cfg.termuxAuth == "key" && cfg.termuxKey.isBlank() -> "选择了密钥认证，但私钥为空"
        cfg.termuxAuth != "key" && cfg.termuxPassword.isBlank() -> "选择了密码认证，但密码为空"
        else -> null
    }

    private fun signature(cfg: AppConfig): String =
        listOf(
            cfg.termuxHost, cfg.termuxPort.toString(), cfg.termuxUser, cfg.termuxAuth,
            cfg.termuxPassword.hashCode().toString(), cfg.termuxKey.hashCode().toString(),
        ).joinToString("|")

    /** 复用还活着的连接；参数变了、过期、探活或轻量探测失败就重连 */
    private fun openWithRetry(cfg: AppConfig): OpenResult = synchronized(lock) {
        val now = System.currentTimeMillis()
        val sig = signature(cfg)
        cached?.let { s ->
            val fresh = now - cachedAt < REUSE_MS
            if (s.isConnected && fresh && cachedSig == sig && pingAlive(s) && probeSession(s)) {
                return@synchronized OpenResult(s, cachedFingerprint, false, true, cachedAuth)
            }
            dropCache()
        }
        var last: Throwable? = null
        repeat(CONNECT_RETRIES) { attempt ->
            try {
                val opened = open(cfg)
                cached = opened.session
                cachedFingerprint = opened.fingerprint
                cachedAt = System.currentTimeMillis()
                cachedSig = sig
                cachedAuth = opened.auth
                return@synchronized OpenResult(opened.session, opened.fingerprint, false, false, opened.auth)
            } catch (t: Throwable) {
                last = t
                dropCache()
                if (attempt == 0 && !isFatalAuth(t)) Thread.sleep(500)
            }
        }
        throw IllegalStateException(last?.message ?: "连接失败")
    }

    /** 复用前探活：发一条 keepalive 并确认连接标记 */
    private fun pingAlive(session: Session): Boolean = try {
        session.sendKeepAliveMsg()
        session.isConnected
    } catch (_: Throwable) {
        false
    }

    /** 真实探测：在缓存会话上开一条短回显通道；失败说明是半开连接，不可复用 */
    private fun probeSession(session: Session): Boolean = try {
        val r = runChannel(session, "echo pf-alive", PROBE_TIMEOUT_MS)
        !r.timedOut && r.out.contains("pf-alive")
    } catch (_: Throwable) {
        false
    }

    private data class Opened(val session: Session, val fingerprint: String, val auth: String)

    private fun open(cfg: AppConfig): Opened {
        val jsch = JSch()
        val useKey = cfg.termuxAuth == "key"
        if (useKey) {
            val priv = cfg.termuxKey.trim().toByteArray(Charsets.UTF_8)
            val pass = cfg.termuxPassphrase.takeIf { it.isNotBlank() }?.toByteArray(Charsets.UTF_8)
            try {
                jsch.addIdentity("pocketforge", priv, null, pass)
            } catch (t: Throwable) {
                throw IllegalStateException("私钥解析失败：确认是完整 PEM（含 -----BEGIN/END-----）、换行未被截断。${describe(t)}")
            }
        }

        val session = jsch.getSession(
            cfg.termuxUser.trim(),
            cfg.termuxHost.trim(),
            cfg.termuxPort.coerceIn(1, 65535),
        )

        // 认证回调：本分叉 JSch 没有独立的键盘交互 setter，UserInfo 需同时实现
        // UIKeyboardInteractive，键盘交互挑战才会走同一凭据。
        val credentials = cfg.termuxPassword
        val info = object : UserInfo, UIKeyboardInteractive {
            override fun getPassword(): String = credentials
            override fun getPassphrase(): String = cfg.termuxPassphrase
            override fun promptPassword(message: String?): Boolean = true
            override fun promptPassphrase(message: String?): Boolean = true
            override fun promptYesNo(message: String?): Boolean = false
            override fun showMessage(message: String?) {}
            override fun promptKeyboardInteractive(
                destination: String?,
                name: String?,
                instruction: String?,
                prompt: Array<String>?,
                echo: BooleanArray?,
            ): Array<String> = Array(prompt?.size ?: 0) { credentials }
        }
        session.setUserInfo(info)

        if (!useKey) session.setPassword(credentials)

        val props = Properties().apply {
            put("StrictHostKeyChecking", "no")
            put(
                "PreferredAuthentications",
                if (useKey) "publickey" else "password,keyboard-interactive,publickey"
            )
            put("ServerAliveInterval", (ALIVE_INTERVAL_MS / 1000).toString())
            put("ServerAliveCountMax", ALIVE_COUNT_MAX.toString())
            put("TCPNoDelay", "true")
            put("ConnectTimeout", (CONNECT_TIMEOUT_MS / 1000).toString())
        }
        session.setConfig(props)
        // 不设置套接字空闲读超时（默认 0 = 关闭）：长命令静默期不会被误杀，
        // 命令是否超时由通道截止时间控制。
        runCatching { session.setServerAliveInterval(ALIVE_INTERVAL_MS) }

        session.connect(CONNECT_TIMEOUT_MS)

        val hostKey = runCatching { session.hostKey?.key }.getOrNull()
        val fp = if (!hostKey.isNullOrBlank()) fingerprintOf(hostKey.toByteArray()) else ""
        if (fp.isNotBlank() && cfg.termuxHostKey.isNotBlank() && cfg.termuxHostKey != fp) {
            runCatching { session.disconnect() }
            throw IllegalStateException(
                "主机指纹不匹配，可能被中间人劫持。\n已记录：${cfg.termuxHostKey}\n本次：$fp\n" +
                    "如果确实重装过 Termux，请在设置里点「信任新指纹」。"
            )
        }
        val learned = fp.isNotBlank() && cfg.termuxHostKey.isBlank()
        val auth = if (useKey) "publickey" else "password"
        return Opened(session, fp, auth)
    }

    private data class ChannelResult(
        val out: String,
        val err: String,
        val timedOut: Boolean,
        val exit: Int,
    )

    /** 在给定会话上执行一条通道命令，轮询到关闭或截止时间；不抛通道超时以外的会话错误 */
    private fun runChannel(session: Session, command: String, timeoutMs: Int): ChannelResult {
        var channel: ChannelExec? = null
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        try {
            channel = session.openChannel("exec") as ChannelExec
            channel.setCommand(command)
            channel.setOutputStream(out)
            channel.setErrStream(err)
            channel.connect(CHANNEL_CONNECT_MS)

            val deadline = System.currentTimeMillis() + timeoutMs
            while (!channel.isClosed && System.currentTimeMillis() < deadline) {
                Thread.sleep(POLL_INTERVAL_MS)
            }
            val timedOut = !channel.isClosed
            val exit = if (!timedOut) safeExitStatus(channel!!) else -1
            return ChannelResult(out.toString("UTF-8").trim(), err.toString("UTF-8").trim(), timedOut, exit)
        } finally {
            runCatching { channel?.disconnect() }
        }
    }

    private fun safeExitStatus(channel: ChannelExec): Int =
        runCatching { channel.exitStatus }.getOrDefault(-1)

    /** 确定性错误：重试无意义，直接返回明确提示 */
    private fun isFatalAuth(t: Throwable): Boolean {
        val msg = (t.message ?: "").lowercase()
        return msg.contains("auth cancel") ||
            (msg.contains("password") && msg.contains("denied")) ||
            msg.contains("指纹不匹配") ||
            msg.contains("私钥解析失败") ||
            msg.contains("hostkey") ||
            msg.contains("publickey")
    }

    private fun describe(t: Throwable): String {
        val msg = t.message ?: t.javaClass.simpleName
        val lower = msg.lowercase()
        return when {
            lower.contains("auth cancel") || (lower.contains("password") && lower.contains("denied")) ->
                "认证被拒绝：核对用户名、密码 / 私钥，注意密码首尾空格"
            lower.contains("connection refused") -> "连接被拒绝：Termux 里 sshd 是否启动、端口是否正确"
            lower.contains("timeout") || lower.contains("timed out") -> "连接超时：主机不可达或 sshd 未监听"
            lower.contains("unknownhost") -> "主机地址无法解析"
            lower.contains("software caused connection abort") ||
                lower.contains("econnaborted") || lower.contains("connection abort") ->
                "连接被中途中止：Termux 可能被后台清理、网络切换或 sshd 重启；请给 Termux 电池白名单并保持网络稳定后重试"
            lower.contains("connection reset") || lower.contains("econnreset") ||
                lower.contains("broken pipe") || lower.contains("reset by peer") ->
                "连接被对端重置：网络抖动或 sshd 断开，已自动重连；反复出现请检查 Termux 存活状态"
            lower.contains("channel is not opened") || lower.contains("session is down") ||
                lower.contains("session down") || lower.contains("connection lost") ||
                lower.contains("lost connection") ->
                "会话已失效，已自动重建连接；若持续失败请重启 Termux 里的 sshd"
            msg.isBlank() -> t.javaClass.simpleName
            else -> msg
        }
    }

    fun fingerprintOf(hostKeyBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(hostKeyBlob)
        val b64 = Base64.encodeToString(digest, Base64.NO_WRAP).trimEnd('=')
        return "SHA256:$b64"
    }

    /** open 结果：session / 指纹 / 是否首次学习 / 是否复用缓存 / 认证方式 */
    private data class OpenResult(
        val session: Session,
        val fingerprint: String,
        val learned: Boolean,
        val reused: Boolean,
        val auth: String,
    )
}
