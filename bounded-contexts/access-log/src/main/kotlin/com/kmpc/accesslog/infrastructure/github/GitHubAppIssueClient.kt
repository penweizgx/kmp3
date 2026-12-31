package com.kmpc.accesslog.infrastructure.github

import com.kmpc.accesslog.application.port.CreatedGitHubIssue
import com.kmpc.accesslog.application.port.GitHubIssueClientPort
import com.kmpc.accesslog.application.port.RemoteGitHubIssueStatus
import com.kmpc.accesslog.domain.IssueState
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import org.slf4j.LoggerFactory
import org.springframework.core.io.ResourceLoader
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 基于 GitHub App 的 REST API 客户端（零外部 SDK 依赖，纯 JDK 21 实现）。
 *
 * - 支持 GitHub 网页直接生成的 PKCS#1（`BEGIN RSA PRIVATE KEY`）与标准 PKCS#8（`BEGIN PRIVATE KEY`）私钥；
 * - RS256 签发短期 App JWT，向 GitHub 换取 1 小时有效的 `ghs_` Installation Token 并内存缓存，到期前 5 分钟自动刷新；
 * - 所有对外请求带超时保护，失败转化为明确业务异常提示调用方。
 */
class GitHubAppIssueClient(
    private val properties: GitHubAppProperties,
    private val resourceLoader: ResourceLoader,
    private val mapper: ObjectMapper = JsonMapper.builder().build(),
    private val clock: Clock = Clock.systemUTC(),
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(properties.timeoutMs.coerceIn(1_000L, 30_000L)))
        .build(),
) : GitHubIssueClientPort {

    private val tokenLock = ReentrantLock()
    @Volatile
    private var cachedToken: CachedInstallationToken? = null
    @Volatile
    private var cachedPrivateKey: PrivateKey? = null

    override fun createIssue(
        repoFullName: String,
        title: String,
        body: String,
        labels: List<String>,
    ): CreatedGitHubIssue {
        val token = getInstallationToken()
        val payload = linkedMapOf<String, Any>(
            "title" to title,
            "body" to body,
        )
        if (labels.isNotEmpty()) {
            payload["labels"] = labels
        }
        val responseBody = sendJsonRequest(
            method = "POST",
            url = "${properties.apiBaseUrl.trimEnd('/')}/repos/$repoFullName/issues",
            bearerToken = token,
            body = payload,
            expectedStatuses = setOf(201),
        )
        val tree = mapper.readTree(responseBody)
        return CreatedGitHubIssue(
            number = tree["number"]?.asInt()
                ?: throw BizException(ErrorCode.SYSTEM_ERROR, "GitHub 响应缺少 issue number"),
            htmlUrl = tree["html_url"]?.asString().orEmpty(),
            state = parseState(tree["state"]?.asString()),
            title = tree["title"]?.asString() ?: title,
        )
    }

    override fun addComment(repoFullName: String, issueNumber: Int, body: String) {
        val token = getInstallationToken()
        sendJsonRequest(
            method = "POST",
            url = "${properties.apiBaseUrl.trimEnd('/')}/repos/$repoFullName/issues/$issueNumber/comments",
            bearerToken = token,
            body = mapOf("body" to body),
            expectedStatuses = setOf(201),
        )
    }

    override fun getIssueStatus(repoFullName: String, issueNumber: Int): RemoteGitHubIssueStatus {
        val token = getInstallationToken()
        val responseBody = sendJsonRequest(
            method = "GET",
            url = "${properties.apiBaseUrl.trimEnd('/')}/repos/$repoFullName/issues/$issueNumber",
            bearerToken = token,
            body = null,
            expectedStatuses = setOf(200),
        )
        val tree = mapper.readTree(responseBody)
        return RemoteGitHubIssueStatus(
            number = tree["number"]?.asInt() ?: issueNumber,
            htmlUrl = tree["html_url"]?.asString().orEmpty(),
            state = parseState(tree["state"]?.asString()),
            title = tree["title"]?.asString().orEmpty(),
        )
    }

    internal fun getInstallationToken(): String {
        val now = clock.instant()
        cachedToken?.takeIf { now.isBefore(it.expiresAt.minusSeconds(REFRESH_SKEW_SECONDS)) }?.let {
            return it.token
        }
        return tokenLock.withLock {
            val recheck = cachedToken
            if (recheck != null && clock.instant().isBefore(recheck.expiresAt.minusSeconds(REFRESH_SKEW_SECONDS))) {
                return recheck.token
            }
            val appId = properties.appId.trim()
            val installationId = properties.installationId.trim()
            if (appId.isEmpty() || installationId.isEmpty()) {
                throw BizException(
                    ErrorCode.PARAM_INVALID,
                    "GitHub App 未配置完整：缺少 KMPC_GITHUB_APP_ID 或 KMPC_GITHUB_INSTALLATION_ID",
                )
            }
            val jwt = signAppJwt(appId, resolvePrivateKey(), clock.instant())
            val url = "${properties.apiBaseUrl.trimEnd('/')}/app/installations/$installationId/access_tokens"
            val responseBody = sendJsonRequest(
                method = "POST",
                url = url,
                bearerToken = jwt,
                body = emptyMap<String, Any>(),
                expectedStatuses = setOf(201),
            )
            val tree = mapper.readTree(responseBody)
            val token = tree["token"]?.asString()?.takeIf { it.isNotBlank() }
                ?: throw BizException(ErrorCode.SYSTEM_ERROR, "换取 GitHub Installation Token 失败：响应为空")
            val expiresAt = tree["expires_at"]?.asString()?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: clock.instant().plusSeconds(3500)
            cachedToken = CachedInstallationToken(token, expiresAt)
            token
        }
    }

    private fun resolvePrivateKey(): PrivateKey {
        cachedPrivateKey?.let { return it }
        val pemContent = when {
            properties.privateKeyPem.isNotBlank() -> properties.privateKeyPem.replace("\\n", "\n")
            properties.privateKeyPath.isNotBlank() -> {
                val res = resourceLoader.getResource(properties.privateKeyPath)
                if (!res.exists()) {
                    throw BizException(
                        ErrorCode.PARAM_INVALID,
                        "GitHub App 私钥文件不存在：${properties.privateKeyPath}",
                    )
                }
                res.inputStream.use { String(it.readAllBytes(), StandardCharsets.UTF_8) }
            }

            else -> throw BizException(
                ErrorCode.PARAM_INVALID,
                "GitHub App 私钥未配置：请设置 KMPC_GITHUB_PRIVATE_KEY_PATH 或 KMPC_GITHUB_PRIVATE_KEY_PEM",
            )
        }
        val key = parseRsaPrivateKey(pemContent)
        cachedPrivateKey = key
        return key
    }

    private fun sendJsonRequest(
        method: String,
        url: String,
        bearerToken: String,
        body: Any?,
        expectedStatuses: Set<Int>,
    ): String {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(properties.timeoutMs.coerceIn(1_000L, 30_000L)))
            .header("Authorization", "Bearer $bearerToken")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "kmp3-access-log-bot")

        if (method == "POST") {
            val json = mapper.writeValueAsString(body ?: emptyMap<String, Any>())
            builder.header("Content-Type", "application/json; charset=UTF-8")
            builder.POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
        } else {
            builder.GET()
        }

        val response = try {
            httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        } catch (ex: Exception) {
            log.warn("调用 GitHub API 失败 [{} {}]：{}", method, url, ex.message)
            throw BizException(ErrorCode.PARAM_INVALID, "调用 GitHub API 失败：${ex.message ?: ex.javaClass.simpleName}")
        }

        if (response.statusCode() !in expectedStatuses) {
            val detail = runCatching { mapper.readTree(response.body())["message"]?.asString() }.getOrNull()
                ?: response.body().take(200)
            log.warn("GitHub API 返回异常状态 [{} {}] → {}：{}", method, url, response.statusCode(), detail)
            throw BizException(
                ErrorCode.PARAM_INVALID,
                "GitHub API 返回 ${response.statusCode()}：$detail",
            )
        }
        return response.body()
    }

    private fun parseState(raw: String?): IssueState =
        if (raw.equals("closed", ignoreCase = true)) IssueState.CLOSED else IssueState.OPEN

    private data class CachedInstallationToken(val token: String, val expiresAt: Instant)

    companion object {
        private const val REFRESH_SKEW_SECONDS = 300L
        private val log = LoggerFactory.getLogger(GitHubAppIssueClient::class.java)

        /** 签发 GitHub App RS256 JWT（`iat = now - 60s`，`exp = now + 540s`）。 */
        fun signAppJwt(appId: String, privateKey: PrivateKey, now: Instant): String {
            val encoder = Base64.getUrlEncoder().withoutPadding()
            val headerJson = """{"alg":"RS256","typ":"JWT"}"""
            val iat = now.epochSecond - 60
            val exp = now.epochSecond + 540
            val payloadJson = """{"iat":$iat,"exp":$exp,"iss":"$appId"}"""
            val signingInput = "${encoder.encodeToString(headerJson.toByteArray(StandardCharsets.UTF_8))}." +
                encoder.encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))

            val signature = Signature.getInstance("SHA256withRSA").apply {
                initSign(privateKey)
                update(signingInput.toByteArray(StandardCharsets.UTF_8))
            }.sign()
            return "$signingInput.${encoder.encodeToString(signature)}"
        }

        /** 解析 PKCS#8（`BEGIN PRIVATE KEY`）或 GitHub 默认的 PKCS#1（`BEGIN RSA PRIVATE KEY`）私钥。 */
        fun parseRsaPrivateKey(pem: String): PrivateKey {
            val isPkcs1 = pem.contains("BEGIN RSA PRIVATE KEY")
            val stripped = pem
                .replace(Regex("-----BEGIN [A-Z ]+-----"), "")
                .replace(Regex("-----END [A-Z ]+-----"), "")
                .replace(Regex("\\s+"), "")
            val rawBytes = Base64.getDecoder().decode(stripped)
            val pkcs8Bytes = if (isPkcs1) wrapPkcs1InPkcs8(rawBytes) else rawBytes
            return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
        }

        /** 将 PKCS#1 RSAPrivateKey DER 包装为标准 PKCS#8 PrivateKeyInfo DER。 */
        private fun wrapPkcs1InPkcs8(pkcs1: ByteArray): ByteArray {
            // AlgorithmIdentifier: SEQUENCE { OID 1.2.840.113549.1.1.1 (rsaEncryption), NULL }
            val rsaAlgId = byteArrayOf(
                0x30, 0x0D,
                0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
                0x05, 0x00,
            )
            val version = byteArrayOf(0x02, 0x01, 0x00)
            val octetString = derWrap(0x04, pkcs1)
            val body = ByteArrayOutputStream().apply {
                write(version)
                write(rsaAlgId)
                write(octetString)
            }.toByteArray()
            return derWrap(0x30, body)
        }

        private fun derWrap(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len <= 0xFF -> {
                    out.write(0x81)
                    out.write(len)
                }

                len <= 0xFFFF -> {
                    out.write(0x82)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }

                else -> {
                    out.write(0x83)
                    out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}
