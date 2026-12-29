package com.ecency.app

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The manifest's ecency.com app links, against RN's (android/app/src/main/AndroidManifest.xml). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppLinksTest {
    private fun opensHere(url: String): Boolean {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.packageName)
        return context.packageManager.queryIntentActivities(intent, 0).any { it.activityInfo.name == MainActivity::class.java.name }
    }

    @Test
    fun rnsBareFeedAndWavesPathsOpenTheApp() {
        for (url in listOf("https://ecency.com/trending", "https://ecency.com/hot", "https://ecency.com/created", "https://ecency.com/waves", "https://ecency.com/waves/alice/wave-1")) {
            assertTrue(url, opensHere(url))
        }
        // and the ones the app had before
        assertTrue(opensHere("https://ecency.com/@alice/post"))
        assertTrue(opensHere("https://ecency.com/trending/photography"))
    }

    /** #3641: ecency.com/waves-signin carries Waves's sign-in code: it is Waves's link (the site lists it for Waves), never this app's. */
    @Test
    fun wavesSignInIsNotThisAppsLink() {
        assertEquals(false, opensHere("https://ecency.com/waves-signin?status=success&username=alice&code=c"))
        assertTrue("the waves feed next to it still opens here", opensHere("https://ecency.com/waves"))
    }

    /** #3753: a conversation's link (ecency.com/chats/<channel id>) and the Chats tab open the app. */
    @Test
    fun chatLinksOpenTheApp() {
        for (url in listOf("https://ecency.com/chats", "https://ecency.com/chats/sk6xregduj81pj5hx67a3r8ath")) {
            assertTrue(url, opensHere(url))
        }
        assertEquals(false, opensHere("https://ecency.com/chatsx"))
    }

    /** #3819: the "1-Click login" link of the account e-mail. That one path only: the website's own logins are around it. */
    @Test
    fun theAccountEmailsLoginLinkOpensTheApp() {
        assertTrue(opensHere("https://ecency.com/auth/app?username=alice&code=abc"))
        for (url in listOf("https://ecency.com/auth/app/more", "https://ecency.com/auth/application", "https://ecency.com/auth/", "https://evil.example/auth/app")) {
            assertEquals(url, false, opensHere("$url?username=alice&code=abc"))
        }
    }

    /**
     * #3655: `/auth` and the paths under it are the website's own logins (HiveSigner's callback, Hive Keychain). The app
     * taking one left a website login unfinished; the app signs in through its own loopback redirect,
     * `ecency://auth-transfer` and the one path above.
     */
    @Test
    fun theWebsitesLoginCallbackStaysInTheBrowser() {
        for (path in listOf("/auth", "/auth/hs-callback", "/auth/keychain-mobile", "/auth/keychain-sign")) {
            for (query in listOf("", "?code=abc", "?code=abc&state=xyz", "?username=alice&code=abc")) {
                val url = "https://ecency.com$path$query"
                assertEquals(url, false, opensHere(url))
            }
        }
        assertTrue(opensHere("https://ecency.com/signup?referral=alice"))
        assertTrue(opensHere("https://ecency.com/purchase"))
    }

    @Test
    fun otherPathsAndHostsStayInTheBrowser() {
        for (url in listOf("https://ecency.com/payout", "https://ecency.com/faq", "https://evil.example/trending")) {
            assertEquals(url, false, opensHere(url))
        }
    }
}
