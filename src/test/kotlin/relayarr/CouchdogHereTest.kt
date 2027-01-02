package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import relayarr.pairing.CouchdogHere
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CouchdogHereTest {
    private fun answering(body: String, status: HttpStatusCode = HttpStatusCode.OK) = CouchdogHere(HttpClient(MockEngine { request ->
        assertEquals("http://127.0.0.1:8787/household/about", request.url.toString(), "this computer alone is asked")
        respond(body, status)
    }))

    @Test
    fun `a Couchdog on this computer opens at its Sources, and one not set up yet at its start`() = runBlocking {
        val found = answering("""{"id":"a1","name":"Home"}""").look()!!
        assertEquals("http://192.0.2.7:8787/you/sources", found.address("192.0.2.7"))
        assertEquals("http://localhost:8787/", answering("""{"settingUp":true}""").look()!!.address("localhost"))
    }

    @Test
    fun `anything else there isn't one`() = runBlocking {
        for (other in listOf("<html>", "[]", "{}", """{"version":"1"}""", "")) assertNull(answering(other).look(), other)
        assertNull(answering("""{"id":"a1"}""", HttpStatusCode.NotFound).look())
        assertNull(CouchdogHere(HttpClient(MockEngine { throw IOException("refused") })).look())
    }
}
