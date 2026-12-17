package relayarr.popular

/**
 * One change a popular setting's Apply makes to an app: [what] it is, in words for the page and the log, and how it's
 * made.
 */
class Change(val what: String, val run: suspend () -> Unit)

/** What an Apply did: the changes, in words, and why the app refused one, in its own words. */
data class Applied(
    val app: String,
    val setting: String,
    val changes: List<String>,
    val refused: String? = null,
    /** Why nothing was written though something may have been asked: what was kept, and how to change it. */
    val kept: String? = null,
) {
    /** One sentence for the page. */
    fun said(): String = when {
        refused != null -> "$app refused: $refused"
        kept != null -> kept
        changes.isEmpty() -> "$app already has that: nothing to change."
        else -> "Done: ${changes.joinToString("; ").replaceFirstChar(Char::uppercase)}."
    }
}

/**
 * Makes [changes]: what the page's Apply runs. The first refusal stops the rest and is
 * said in the app's words ([relayarr.arr.ApiException.said]).
 */
suspend fun apply(app: String, setting: String, changes: suspend () -> List<Change>): Applied {
    val list = try {
        changes()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        return Applied(app, setting, emptyList(), refused = reason(e))
    }
    val done = mutableListOf<String>()
    for (change in list) {
        try {
            change.run()
            done += change.what
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Applied(app, setting, done, refused = reason(e))
        }
    }
    return Applied(app, setting, done)
}

/** How [reason] begins when the app didn't answer, rather than refused. */
const val NO_ANSWER = "it didn't answer"

/** An app's reason for a refusal, or that it didn't answer. */
fun reason(e: Exception): String = when (e) {
    is relayarr.arr.ApiException -> e.said
    is java.io.IOException -> "$NO_ANSWER (${e.message ?: e::class.simpleName})"
    else -> e.message ?: e::class.simpleName.orEmpty()
}
