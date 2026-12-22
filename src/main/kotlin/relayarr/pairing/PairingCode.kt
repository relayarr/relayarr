package relayarr.pairing

/**
 * How the six-digit pairing code is written for people: `081-576`. The code itself is the six digits `081576`, which
 * is all that goes over the wire and all the page's text holds (spec 5): the dash is drawn by the page's style.
 */
object PairingCode {
    /** [code] (six digits) as written where text may hold a dash (the log): `081-576`. Anything else is returned as it is. */
    fun show(code: String): String = if (code.length == DIGITS) "${code.take(HALF)}-${code.drop(HALF)}" else code

    /**
     * [code] (six digits) as the page holds it: its two halves with a drawn dash between (`.code-dash`, whose style
     * draws it), so the text is only the digits. Anything that isn't six digits is returned as it is.
     */
    fun markup(code: String): String =
        if (code.length == DIGITS) """<span>${code.take(HALF)}</span><span class="code-dash" aria-hidden="true"></span><span>${code.drop(HALF)}</span>""" else code

    private const val DIGITS = 6
    private const val HALF = 3
}
