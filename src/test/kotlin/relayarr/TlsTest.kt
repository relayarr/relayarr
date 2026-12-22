package relayarr

import relayarr.pairing.Tls
import relayarr.pairing.certificateCheck
import relayarr.source.PathMap
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
    fun `a bad setting is ignored whole, saying which value and why, and a good one is read`() {
        val bad = PathMap.read("/tv=/data/tv, movies=/data/movies")
        assertEquals("/tv", bad.map.toSpace("/tv"), "no mapping at all")
        assertTrue("\"movies=/data/movies\" isn't /app/folder=/couchdog/folder" in bad.ignored!!, bad.ignored)
        assertFalse("RELAYARR" in bad.ignored!!, "the banner names no variable")
        assertTrue("/tv=/data/tv, movies=/data/movies" in bad.ignored!!, bad.ignored)
        val good = PathMap.read("/tv=/data/tv")
        assertNull(good.ignored)
        assertEquals("/data/tv/Show", good.map.toSpace("/tv/Show"))
        assertNull(PathMap.read(null).ignored)
        assertEquals(bad.ignored, relayarr.Config(mapOf("RELAYARR_PATHS" to "/tv=/data/tv, movies=/data/movies")).pathsIgnored, "Relayarr starts: its settings are read")
    }

    @Test
    fun `a Windows folder is inside another by either slash, whatever the case`() {
        assertTrue(PathMap.isIn("""C:\Media\tv""", """C:\Media"""))
        assertTrue(PathMap.isIn("c:/media/TV/Show", """C:\Media\"""))
        assertFalse(PathMap.isIn("""C:\Media2\tv""", """C:\Media"""))
        assertTrue(PathMap.isIn("""\\nas\share\tv""", """\\NAS\share"""))
        assertFalse(PathMap.isIn("""\\nas\share2\tv""", """\\nas\share"""), "a share's prefix isn't the share")
        assertTrue(PathMap.isIn("""C:\Media""", """C:\"""), "a drive's root holds its folders")
        assertTrue(PathMap.isIn("""C:\Media\tv""", """C:\"""))
        assertFalse(PathMap.isIn("/media/tv", """C:\Media"""), "a Linux path is never in a Windows folder")
        assertFalse(PathMap.isIn("""C:\Media\tv""", "/media"))
        // A long path is a Windows path, but not the drive-letter form of the same folder.
        assertTrue(PathMap.isIn("""\\?\C:\Media\tv""", """\\?\c:\media"""))
        assertFalse(PathMap.isIn("""\\?\C:\Media\tv""", """C:\Media"""))
        // A share with forward slashes isn't taken for a Windows path: compared as written.
        assertFalse(PathMap.isIn("//nas/share/tv", "//NAS/share"))
        assertTrue(PathMap.isIn("//nas/share/tv", "//nas/share"))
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
