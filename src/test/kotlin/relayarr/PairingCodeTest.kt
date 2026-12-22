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
    }

    @Test
    fun `a code is read with or without a dash or a space`() {
        for (typed in listOf("081576", "081-576", "081 576", " 081 - 576 ", "081\u2013576", "081\u2011576", "081-576\n")) {
            assertEquals("081576", PairingCode.read(typed), typed)
        }
    }

    @Test
    fun `reading leaves what isn't a separator`() {
        assertEquals("08157x", PairingCode.read("081-57x"))
        assertEquals("", PairingCode.read(" - "))
    }
}
