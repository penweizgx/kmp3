package com.kmpc.accesslog.infrastructure.github

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "kmpc.github-issue")
data class GitHubAppProperties(
    val enabled: Boolean = false,
    val apiBaseUrl: String = "https://api.github.com",
    val appId: String = "",
    val installationId: String = "",
    val privateKeyPath: String = "",
    val privateKeyPem: String = "",
    val allowedRepos: List<String> = listOf(
        "penweizgx/kmp3",
        "penweizgx/kmp-admin-vue",
        "penweizgx/kmp-docs",
    ),
    val timeoutMs: Long = 10_000L,
)
