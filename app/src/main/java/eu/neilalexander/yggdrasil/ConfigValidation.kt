package eu.neilalexander.yggdrasil

import org.json.JSONObject

private val PRIVATE_KEY_REGEX = Regex("^[0-9a-fA-F]{128}$")

/**
 * Yggdrasil private keys are 64-byte ed25519 keys, hex-encoded, i.e. the
 * "PrivateKey" value from yggdrasil.conf.
 */
fun isValidPrivateKey(key: String): Boolean = PRIVATE_KEY_REGEX.matches(key)

/**
 * Detects peer URIs whose host is an IPv6 literal without square brackets,
 * e.g. "tls://fe80::1:12345". Go's URL parser rejects these, so Yggdrasil
 * would refuse to start with such a peer in the config. The correct form is
 * "tls://[fe80::1%25wlan0]:12345".
 */
fun isUnbracketedIPv6Peer(uri: String): Boolean {
    val schemeEnd = uri.indexOf("://")
    if (schemeEnd < 0) return false
    val authority = uri.substring(schemeEnd + 3)
        .takeWhile { it != '/' && it != '?' && it != '#' }
        .substringAfterLast('@')
    return !authority.startsWith("[") && authority.count { it == ':' } > 1
}

/** Returns the configured peers that Yggdrasil would fail to parse. */
fun findUnparseablePeers(config: JSONObject): List<String> {
    val peers = config.optJSONArray("Peers") ?: return emptyList()
    return (0 until peers.length())
        .map { peers.optString(it) }
        .filter { isUnbracketedIPv6Peer(it) }
}
