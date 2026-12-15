package relayarr

import relayarr.pairing.Tls
import relayarr.pairing.certificateCheck
import relayarr.source.PathMap
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TlsTest {
    @Test
    fun `the check is SHA-256 in base32, its first 8 characters, as Couchdog computes it`() {
        // Python: base64.b32encode(hashlib.sha256(b"").digest())[:8]
        assertEquals("4OYMIQUY", certificateCheck(ByteArray(0)))
        assertEquals("U7TFL5NK", certificateCheck("relayarr".toByteArray()))
    }

    @Test
    fun `the certificate is made once and kept`() {
        val dir = Files.createTempDirectory("relayarr-tls")
        val first = Tls(dir)
        val again = Tls(dir)
        assertEquals(first.check, again.check)
        assertEquals(certificateCheck(first.certificate.encoded), first.check)
        // A key of today's strength, signed with SHA-256: it's pinned for good.
        val key = first.certificate.publicKey as java.security.interfaces.RSAPublicKey
        assertTrue(key.modulus.bitLength() >= 3072, "a ${key.modulus.bitLength()}-bit key")
        assertEquals("SHA256withRSA", first.certificate.sigAlgName)
        // Valid for long: Couchdog pins it.
        assertTrue(first.certificate.notAfter.toInstant().isAfter(java.time.Instant.now().plus(java.time.Duration.ofDays(3650))))
    }

    @Test
    fun `paths map by whole segments`() {
        val map = PathMap.parse("/tv=/data/tv, /movies=/data/movies")
        assertEquals("/data/tv/Show/a.mkv", map.toSpace("/tv/Show/a.mkv"))
        assertEquals("/data/tv", map.toSpace("/tv"))
        assertEquals("/tv2/Show", map.toSpace("/tv2/Show"))
        assertTrue(PathMap.isIn("/data/tv/Anime", "/data/tv"))
        assertFalse(PathMap.isIn("/data/tv2", "/data/tv"))
        // The most specific mapping wins, whatever the order given.
        val nested = PathMap.parse("/data=/srv,/data/tv=/media/tv")
        assertEquals("/media/tv/Show", nested.toSpace("/data/tv/Show"))
        assertEquals("/srv/movies/Film", nested.toSpace("/data/movies/Film"))
    }
}
