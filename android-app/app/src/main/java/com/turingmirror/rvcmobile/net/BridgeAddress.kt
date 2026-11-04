package com.turingmirror.rvcmobile.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun bridgeAddress(value: String): HttpUrl {
    val input = value.trim()
    require(input.isNotBlank()) { "invalid_address" }
    val normalized = if ("://" in input) input else "http://$input"
    val url = requireNotNull(normalized.toHttpUrlOrNull()) { "invalid_address" }
    require(url.username.isEmpty() && url.password.isEmpty() && url.encodedPath == "/" && url.query == null && url.fragment == null) { "invalid_address" }
    val authority = normalized.substringAfter("://").substringBefore('/')
    val explicitPort = if (authority.startsWith("[")) authority.substringAfter(']', "").startsWith(':')
        else authority.count { it == ':' } == 1
    return if (!explicitPort && url.scheme == "http") url.newBuilder().port(8787).build() else url
}
