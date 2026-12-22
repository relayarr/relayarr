package relayarr.pairing

/**
 * How the six-digit pairing code is written for people and read back: shown as `081-576` (the code itself is still
 * the six digits `081576`, which is what goes over the wire), and read with or without the dash, a space, or neither.
 */
object PairingCode {
    /** [code] (six digits) as shown: `081-576`. Anything that isn't six digits is returned as it is. */
    fun show(code: String): String = if (code.length == DIGITS) "${code.take(HALF)}-${code.drop(HALF)}" else code

    /** [typed] without the spaces, dashes and the like a person may put between the digits: `081-576` is `081576`. */
    fun read(typed: String): String = typed.filterNot { it.isWhitespace() || it in SEPARATORS }

    private const val DIGITS = 6
    private const val HALF = 3
    private const val SEPARATORS = "-\u2010\u2011\u2012\u2013\u2014\u2212"
}
