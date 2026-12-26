package com.agent2api.service.plugin

import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.UpstreamHttp
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * CodeArts 对话会话心跳（`http.codearts-session.v1`）的安卓宿主实现，对应桌面端
 * `plugin_host/wasm/codearts_session.rs`。
 *
 * 插件在每轮对话开始时调用 `codearts.session.open`，宿主向上游登记会话并每 30 秒续一次
 * `busy` 心跳；结束时 `codearts.session.close` 发一次 `idle` 注销。上游以会话账号的
 * 身份维度限制并发（每账号三路）。
 */
object CodeArtsSession {

    private const val ORIGIN = "https://snap-access.cn-north-4.myhuaweicloud.com"
    private const val HEARTBEAT = "/snap-manager/v1/chat-session/heartbeat"
    private const val HOST = "snap-access.cn-north-4.myhuaweicloud.com"
    private const val RESPONSE_LIMIT = 64 * 1024
    private const val HEARTBEAT_INTERVAL_MS = 30_000L
    private const val REQUEST_TIMEOUT_MS = 20_000L

    private const val CODE = "codearts_session_unavailable"

    class CodeArtsSessionException(message: String, val code: String = CODE) : Exception(message)

    private class Session(
        val id: String,
        val secret: JsonObject,
        val agent: String,
        @Volatile var closed: Boolean = false,
    )

    private val sessions = ConcurrentHashMap<Long, Session>()

    /** 每身份最多三路对话；用信号量占位，桌面端同语义。 */
    private val slots = ConcurrentHashMap<String, Semaphore>()

    fun open(accountId: Long, credentials: JsonObject?, http: UpstreamHttp, agent: String = ""): JsonObject {
        if (sessions[accountId]?.closed == false) invalid()
        val secret = credentials ?: invalid()
        field(secret, "access_key_id")
        field(secret, "secret_access_key")
        field(secret, "security_token")
        val identity = identityOf(secret, accountId)
        val slot = slots.computeIfAbsent(identity) { Semaphore(3) }
        if (!slot.tryAcquire()) throw CodeArtsSessionException(
            "CodeArts 当前账号已有三路对话，请稍后重试",
            "codearts_concurrency_limited",
        )
        val id = CodeArtsSigning.randomHex(16)
        val session = Session(id = id, secret = secret, agent = agent)
        sessions[accountId] = session
        val first = runCatching { runBlocking { heartbeat(session, http, "busy") } }
        if (first.isFailure) {
            sessions.remove(accountId)
            slot.release()
            throw CodeArtsSessionException(
                "CodeArts 本次会话准备或心跳未完成，未使用其他账号或旧会话",
            )
        }
        Thread({ loop(session, http, slot) }, "a2a-codearts-session-$id").apply { isDaemon = true }.start()
        return buildJsonObject { put("id", id) }
    }

    fun close(accountId: Long): JsonElement {
        val session = sessions.remove(accountId) ?: return JsonNull
        session.closed = true
        return JsonNull
    }

    private fun loop(session: Session, http: UpstreamHttp, slot: Semaphore) {
        try {
            while (!session.closed) {
                Thread.sleep(HEARTBEAT_INTERVAL_MS)
                if (session.closed) break
                if (runCatching { runBlocking { heartbeat(session, http, "busy") } }.isFailure) break
            }
            runCatching { runBlocking { heartbeat(session, http, "idle") } }
        } finally {
            session.closed = true
            slot.release()
        }
    }

    private suspend fun heartbeat(session: Session, http: UpstreamHttp, status: String) {
        if (session.closed) throw CodeArtsSessionException("CodeArts 会话已结束")
        val secret = session.secret
        val trace = CodeArtsSigning.randomHex(16)
        val extra = LinkedHashMap<String, String>()
        extra["content-type"] = "application/json"
        extra["accept"] = "application/json"
        extra["x-language"] = "en-us"
        extra["x-client-type"] = "kernel"
        extra["user-session-id"] = session.id
        extra["x-snap-traceid"] = trace
        extra["x-security-token"] = field(secret, "security_token")
        extra["x-sdk-date"] = CodeArtsSigning.sdkDate()
        extra["host"] = HOST
        val headers = CodeArtsSigning.signSdk(
            method = "PUT",
            canonicalPath = HEARTBEAT,
            query = "status=$status",
            body = "{}".toByteArray(Charsets.UTF_8),
            accessKey = field(secret, "access_key_id"),
            secretKey = field(secret, "secret_access_key"),
            extra = extra,
        )
        val mutable = LinkedHashMap(headers)
        if (session.agent.isNotEmpty()) mutable["user-agent"] = session.agent
        val response = runCatching {
            http.execute(
                OutboundRequest(
                    method = "PUT",
                    url = "$ORIGIN$HEARTBEAT?status=$status",
                    headers = mutable.toMap(),
                    body = "{}",
                    timeoutMs = REQUEST_TIMEOUT_MS,
                ),
            )
        }.getOrElse { throw CodeArtsSessionException(invalidMessage()) }
        var total = 0
        val bytes = response.body.fold(ByteArray(0)) { acc, chunk ->
            total += chunk.size
            if (total > RESPONSE_LIMIT) throw CodeArtsSessionException(invalidMessage())
            acc + chunk
        }
        val value = runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
            ?: throw CodeArtsSessionException(invalidMessage())
        if (response.status != 200 || (value["status"] as? kotlinx.serialization.json.JsonPrimitive)?.content != "ok") {
            throw CodeArtsSessionException(invalidMessage())
        }
    }

    private fun identityOf(secret: JsonObject, accountId: Long): String {
        val domain = optional(secret, "domain_id")
        val user = optional(secret, "user_id")
        return if (domain != null && user != null) "$domain:$user" else "account:$accountId"
    }

    private fun invalidMessage() = "CodeArts 本次会话准备或心跳未完成，未使用其他账号或旧会话"

    private fun invalid(): Nothing = throw CodeArtsSessionException(invalidMessage())

    private fun optional(root: JsonObject, name: String): String? =
        (root[name] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun field(root: JsonObject, name: String): String {
        val value = optional(root, name) ?: invalid()
        if (value.length > 1024) invalid()
        return value
    }
}
