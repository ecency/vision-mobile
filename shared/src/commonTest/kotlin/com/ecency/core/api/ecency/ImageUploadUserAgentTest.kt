package com.ecency.core.api.ecency

import com.ecency.core.auth.ClientIdentity
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** #3796: an upload names the app with the build's user agent, like every other call to an Ecency host. */
class ImageUploadUserAgentTest {
    private val build = "TestBuild/1.2.3"
    private val file = UploadFile(ByteArray(10), "a.jpg", "image/jpeg")

    /** The user agent each request went out with, in order. */
    private fun sent(transport: (HttpClient) -> KtorImageUploadTransport, url: String): List<String?> {
        val seen = mutableListOf<String?>()
        HttpClient(MockEngine { request ->
            seen += request.headers[HttpHeaders.UserAgent]
            respond("""{"url":"https://images.ecency.com/a.jpg"}""", HttpStatusCode.OK)
        }).use { client -> runBlocking { transport(client).upload(url, "Bearer t", file) { _, _ -> } } }
        return seen
    }

    @Test
    fun anUploadToTheEcencyImageHostCarriesTheBuildUserAgent() {
        assertEquals(listOf<String?>(build), sent({ KtorImageUploadTransport(it, build) }, "https://i.ecency.com/hs"))
        assertEquals(listOf<String?>(build), sent({ KtorImageUploadTransport(it, build) }, "https://images.ecency.com/hs"))
    }

    @Test
    fun withoutAConfiguredUserAgentTheUploadCarriesTheDefault() {
        assertEquals(listOf<String?>(ClientIdentity.DEFAULT_USER_AGENT), sent({ KtorImageUploadTransport(it) }, "https://i.ecency.com/hs"))
    }

    @Test
    fun anUploadToAHostThatIsNotFirstPartyCarriesNoBuildUserAgent() {
        for (url in listOf("https://images.example/hs", "https://ecency.com.example/hs", "http://i.ecency.com/hs")) {
            // nothing of the app's own: the HTTP stack's default, which the mock engine leaves out
            assertEquals(listOf<String?>(null), sent({ KtorImageUploadTransport(it, build) }, url), url)
        }
    }

    @Test
    fun theAppsTransportCarriesTheBuildUserAgentAndFallsBackLikeTheAuthServices() {
        assertEquals(build, KtorImageUploadTransport.platform(build).userAgent)
        // a missing, blank or unusable configured value falls back to the default, as for the auth services
        for (configured in listOf(null, "", " ", "Bad\nAgent")) {
            assertEquals(ClientIdentity.DEFAULT_USER_AGENT, KtorImageUploadTransport.platform(configured).userAgent, "$configured")
        }
    }
}
