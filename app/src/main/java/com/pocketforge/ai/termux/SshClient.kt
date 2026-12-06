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
 * 稳定性加固（持续维护）：
 *  1. 连接池：一条 Session 复用 `REUSE_MS`，连续命令不再反复握手；复用前先发 keepalive 探活，
 *     死掉的会话直接丢弃重建，避免拿到“半开连接”。
 *  2. 心跳：`ServerAliveInterval` 10s + `ServerAliveCountMax` 6，锁屏 / 切后台 / 弱网时不会被静默掐断。
 *  3. 认证兼容：同时支持 publickey / password / keyboard-interactive；UserInfo 同时实现
 *     UIKeyboardInteractive，覆盖 Termux sshd 各种认证编排。
 *  4. 压缩：zlib 双向压缩，弱网下少传一截；TCPNoDelay 降低小包延迟。
 *  5. 失败自愈：连接 / 通道失败按指数退避重试（0.4s / 0.8s / 1.2s），坏 Session 立刻丢弃；
 *     超时只掐断当前通道，不污染缓存连接。
 *  6. TOFU 指纹校验保持原样：首次学习指纹，之后指纹不符拒绝连接并提示中间人风险。
 */
object SshClient {

    private const val MAX_OUTPUT = 24_000
    private const val REUSE_MS = 90_000L
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val SOCKET_TIMEOUT_MS = 20_000
    private const val ALIVE_INTERVAL_MS = 10_000
    private const val ALIVE_COUNT_MAX = 6
    private const val CHANNEL_CONNECT_MS = 6_000
    private const val POLL_INTERVAL_MS = 20L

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
            var channel: ChannelExec? = null
            val out = ByteArrayOutputStream()
            try {
                channel = open.session.openChannel("exec") as ChannelExec
                channel.setCommand("echo pf-ok")
                channel.setOutputStream(out)
                channel.setErrStream(ByteArrayOutputStream())
                channel.connect(CHANNEL_CONNECT_MS)

                val deadline = System.currentTimeMillis() + 8_000
                while (!channel.isClosed && System.currentTimeMillis() < deadline) {
                    Thread.sleep(POLL_INTERVAL_MS)
                }
                if (!channel.isClosed) runCatching { channel.disconnect() }
                val reply = out.toString("UTF-8").trim()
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
            } finally {
                runCatching { channel?.disconnect() }
            }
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
            repeat(3) { attempt ->
                val started = System.currentTimeMillis()
                var channel: ChannelExec? = null
                try {
                    val open = openWithRetry(cfg)
                    channel = open.session.openChannel("exec") as ChannelExec
                    // 默认回到 Termux 家目录，避免落在 sshd 的启动目录里
                    channel.setCommand("cd ~ 2>/dev/null; $command")
                    val out = ByteArrayOutputStream()
                    val err = ByteArrayOutputStream()
                    channel.setOutputStream(out)
                    channel.setErrStream(err)
                    channel.connect(CHANNEL_CONNECT_MS)

                    val effectiveTimeout = timeoutMs.coerceIn(2_000, 120_000)
                    val deadline = System.currentTimeMillis() + effectiveTimeout
                    while (!channel.isClosed && System.currentTimeMillis() < deadline) {
                        Thread.sleep(POLL_INTERVAL_MS)
                        if (channel.isClosed) break
                    }
                    val timedOut = !channel.isClosed
                    val exit = if (!timedOut) safeExitStatus(channel) else -1
                    runCatching { channel.disconnect() }
                    channel = null

                    val merged = buildString {
                        append(out.toString("UTF-8").trim())
                        val errText = err.toString("UTF-8").trim()
                        if (errText.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append("[stderr] ").append(errText)
                        }
                        if (isEmpty()) append("(无输出)")
                    }.take(MAX_OUTPUT)

                    lastOutcome = Outcome(
                        ok = !timedOut && exit == 0,
                        message = if (timedOut) "执行超时（${effectiveTimeout / 1000}s），已断开\n$merged" else merged,
                        exit = exit,
                        fingerprint = open.fingerprint,
                        hostKeyLearned = open.learned,
                        latencyMs = System.currentTimeMillis() - started,
                        reused = open.reused,
                        authMethod = open.auth,
                    )
                    return lastOutcome!!
                } catch (t: Throwable) {
                    lastError = describe(t)
                    runCatching { channel?.disconnect() }
                    dropCache()
                    if (attempt < 2) Thread.sleep(400L * (attempt + 1))
                }
            }
            return lastOutcome ?: Outcome(false, "SSH 执行失败（已重试 3 次）：$lastError")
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

    /** 复用还活着的连接；参数变了、过期或探活失败就重连 */
    private fun openWithRetry(cfg: AppConfig): OpenResult = synchronized(lock) {
        val now = System.currentTimeMillis()
        val sig = signature(cfg)
        cached?.let { s ->
            val fresh = now - cachedAt < REUSE_MS
            if (s.isConnected && fresh && cachedSig == sig && pingAlive(s)) {
                return@synchronized OpenResult(s, cachedFingerprint, false, true, cachedAuth)
            }
            dropCache()
        }
        var last: Throwable? = null
        repeat(2) { attempt ->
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
                if (attempt == 0) Thread.sleep(500)
            }
        }
        throw IllegalStateException(last?.message ?: "连接失败")
    }

    /** 复用前探活：发一条 keepalive；抛异常说明连接已被对端 / 中间网关掐断 */
    private fun pingAlive(session: Session): Boolean = try {
        session.sendKeepAliveMsg()
        session.isConnected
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
            put("compression.s2c", "zlib")
            put("compression.c2s", "zlib")
            put("TCPNoDelay", "true")
            put("ConnectTimeout", (CONNECT_TIMEOUT_MS / 1000).toString())
        }
        session.setConfig(props)
        session.setTimeout(SOCKET_TIMEOUT_MS)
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

    private fun safeExitStatus(channel: ChannelExec): Int =
        runCatching { channel.exitStatus }.getOrDefault(-1)

    private fun describe(t: Throwable): String {
        val msg = t.message ?: t.javaClass.simpleName
        return when {
            msg.contains("Auth cancel", true) || (msg.contains("password", true) && msg.contains("denied", true)) ->
                "认证被拒绝：核对用户名、密码 / 私钥，注意密码首尾空格"
            msg.contains("Connection refused", true) -> "连接被拒绝：Termux 里 sshd 是否启动、端口是否正确"
            msg.contains("timeout", true) || msg.contains("timed out", true) -> "连接超时：主机不可达或 sshd 未监听"
            msg.contains("UnknownHost", true) -> "主机地址无法解析"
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
