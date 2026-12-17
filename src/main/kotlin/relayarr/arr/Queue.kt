package relayarr.arr

import kotlinx.serialization.json.JsonElement

/** Every record of Sonarr's or Radarr's queue, read a page at a time with [page] (its page number and size). */
suspend fun queueRecords(page: suspend (Int, Int) -> JsonElement): List<JsonElement> {
    val all = mutableListOf<JsonElement>()
    var number = 1
    while (true) {
        val reply = page(number, QUEUE_PAGE)
        val records = reply["records"].arr()
        all += records
        if (records.isEmpty() || number * QUEUE_PAGE >= (reply["totalRecords"].int() ?: 0)) return all
        number++
    }
}

/**
 * The download a queue record is part of. Sonarr lists a season pack as a record per episode, all with the pack's
 * download client id; a release still pending (delayed, or held back) has none, and its records share its name, its
 * indexer and its protocol.
 */
fun downloadOf(record: JsonElement): String =
    record["downloadId"].str() ?: "pending:${record["title"].str()}|${record["indexer"].str()}|${record["protocol"].str()}"

/** A download's queue item id, as `downloads/status` and a `stuck` event both name it: the lowest of its records' ids. */
fun itemIdOf(records: List<JsonElement>): Int? = records.mapNotNull { it["id"].int() }.minOrNull()

const val QUEUE_PAGE = 200
