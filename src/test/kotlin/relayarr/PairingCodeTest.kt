package relayarr

import relayarr.pairing.PairingCode
import kotlin.test.Test
import kotlin.test.assertEquals

class PairingCodeTest {
    @Test
    fun `six digits are shown with a dash in the middle`() {
        assertEquals("081-576", PairingCode.show("081576"))
        assertEquals("000-000", PairingCode.show("000000"))
    }

    @Test
    fun `anything that isn't six digits long is shown as it is`() {
        assertEquals("", PairingCode.show(""))
        assertEquals("12345", PairingCode.show("12345"))
        assertEquals("12345", PairingCode.markup("12345"))
    }

    @Test
    fun `the page's markup is the two halves with a drawn dash between and no dash in its text`() {
        val markup = PairingCode.markup("081576")
        assertEquals("""<span>081</span><span class="code-dash" aria-hidden="true"></span><span>576</span>""", markup)
        assertEquals("081576", markup.replace(Regex("<[^>]*>"), ""))
    }
}
