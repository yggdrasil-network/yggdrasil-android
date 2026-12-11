package eu.neilalexander.yggdrasil

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigValidationTest {
    @Test
    fun detectsUnbracketedIPv6Peers() {
        assertTrue(isUnbracketedIPv6Peer("tls://fe80::1:2:3:4:12345?maxbackoff=1m"))
        assertTrue(isUnbracketedIPv6Peer("tcp://200:1234::1:443"))
        assertTrue(isUnbracketedIPv6Peer("tls://user@fe80::1:12345"))
    }

    @Test
    fun acceptsValidPeers() {
        assertFalse(isUnbracketedIPv6Peer("tls://[fe80::1:2:3:4%25wlan0]:12345"))
        assertFalse(isUnbracketedIPv6Peer("tcp://[200:1234::1]:443?key=abc"))
        assertFalse(isUnbracketedIPv6Peer("tls://1.2.3.4:1234"))
        assertFalse(isUnbracketedIPv6Peer("quic://example.com:443"))
        assertFalse(isUnbracketedIPv6Peer("wss://example.com/path:with:colons"))
        assertFalse(isUnbracketedIPv6Peer("socks://127.0.0.1:9050/1.2.3.4:1234"))
        assertFalse(isUnbracketedIPv6Peer("unix:///run/yggdrasil.sock"))
        assertFalse(isUnbracketedIPv6Peer("not a uri"))
    }

    @Test
    fun validatesPrivateKeys() {
        assertTrue(isValidPrivateKey("ab".repeat(64)))
        assertTrue(isValidPrivateKey("AB".repeat(64)))
        assertFalse(isValidPrivateKey("ab".repeat(32)))
        assertFalse(isValidPrivateKey("zz".repeat(64)))
        assertFalse(isValidPrivateKey("MC4CAQAwBQYDK2VwBCIEIPxJYRanKS3GXm78NJFfMMNujP9O8eTUPfMAkKxk3ur2"))
        assertFalse(isValidPrivateKey("-----BEGIN PRIVATE KEY-----"))
    }
}
