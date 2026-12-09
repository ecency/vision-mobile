package com.ecency.core.app

import com.ecency.core.api.ecency.KtorImageUploadTransport
import com.ecency.core.auth.ClientIdentity
import com.ecency.core.render.RenderHelper
import com.ecency.core.secure.InMemorySecureStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** #3796: the app's environment gives image uploads the build's user agent, the value its auth services get. */
class ImageUploadWiringTest {
    private fun transport(userAgent: String?): KtorImageUploadTransport =
        assertIs(AppEnvironment.create(InMemorySecureStore(), false, RenderHelper.Platform.ANDROID, null, null, userAgent).imageTransport)

    @Test
    fun theEnvironmentsUploadTransportCarriesTheBuildUserAgent() {
        assertEquals("TestBuild/1.2.3", transport("TestBuild/1.2.3").userAgent)
        assertEquals(ClientIdentity.DEFAULT_USER_AGENT, transport(null).userAgent)
    }
}
