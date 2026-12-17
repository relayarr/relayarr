package relayarr.popular

/**
 * One change a popular setting's Apply makes to an app: [what] it is, in words for the page and the log, and how it's
 * made. Planning, only [what] is said.
 */
class Change(val what: String, val run: suspend () -> Unit)

/** What an Apply did, or (planning) would do: the changes, in words, and why the app refused one, in its own words. */
data class Applied(
    val app: String,
    val setting: String,
    val changes: List<String>,
    val planned: Boolean,
    val refused: String? = null,
    /** Why nothing was written though something may have been asked: what was kept, and how to change it. */
    val kept: String? = null,
) {
    /** One sentence for the page. */
    fun said(): String = when {
        refused != null -> "$app refused: $refused"
        kept != null -> kept
        changes.isEmpty() -> "$app already has that: nothing to change."
        planned -> "Plan only, so nothing was changed. Applying would ${changes.joinToString("; ")}."
        else -> "Done: ${changes.joinToString("; ").replaceFirstChar(Char::uppercase)}."
    }
}

/**
 * Makes [changes], or with [plan] only says them: what the page's Apply runs. The first refusal stops the rest and is
 * said in the app's words ([relayarr.arr.ApiException.said]).
 */
suspend fun apply(app: String, setting: String, plan: Boolean, changes: suspend () -> List<Change>): Applied {
    val list = try {
        changes()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        return Applied(app, setting, emptyList(), plan, refused = reason(e))
    }
    if (plan) return Applied(app, setting, list.map { it.what }, planned = true)
    val done = mutableListOf<String>()
    for (change in list) {
        try {
            change.run()
            done += change.what
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Applied(app, setting, done, planned = false, refused = reason(e))
        }
    }
    return Applied(app, setting, done, planned = false)
}

/** An app's reason for a refusal, or that it didn't answer. */
fun reason(e: Exception): String = when (e) {
    is relayarr.arr.ApiException -> e.said
    is java.io.IOException -> "it didn't answer (${e.message ?: e::class.simpleName})"
    else -> e.message ?: e::class.simpleName.orEmpty()
}
