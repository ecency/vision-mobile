package com.ecency.core.app

import com.ecency.core.auth.AuthHttpRequest
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The offline demo's year recap (#3811): what one demo account hides is its own. */
class DemoRecapTest {
    private val http = DemoAuthServices.create({ 0L }).http

    @AfterTest
    fun tearDown() = DemoAuthServices.demoRecapHidden.clear()

    private suspend fun post(path: String, body: String) =
        http.send(AuthHttpRequest("POST", "https://ecency.com/private-api/recap/$path", mapOf("Content-Type" to "application/json"), body))

    @Test
    fun aRecapOneAccountHidesStaysShownForTheOther() = runTest {
        post("visibility", """{"code":"demo-access-spike-alice","year":2026,"hidden":true}""")
        assertTrue(""""hidden":true""" in post("owner", """{"code":"demo-access-spike-alice","year":2026}""").body)
        assertTrue(""""hidden":false""" in post("owner", """{"code":"demo-access-spike-bob","year":2026}""").body, "bob's own is not hidden")
        // bob showing his own leaves alice's hidden
        post("visibility", """{"code":"demo-access-spike-bob","year":2026,"hidden":false}""")
        assertEquals(404, http.send(AuthHttpRequest("GET", "https://ecency.com/private-api/recap/2026/spike-alice", emptyMap(), null)).status)
        assertEquals(200, http.send(AuthHttpRequest("GET", "https://ecency.com/private-api/recap/2026/spike-bob", emptyMap(), null)).status)
    }
}
