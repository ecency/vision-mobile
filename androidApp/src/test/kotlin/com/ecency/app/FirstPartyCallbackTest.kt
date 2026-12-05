package com.ecency.app

import android.content.pm.PackageInfo
import android.content.pm.Signature
import androidx.test.core.app.ApplicationProvider
import com.ecency.core.auth.FirstPartyApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.MessageDigest

/**
 * #3641: Android cannot tell which app asked for a sign-in code, so the code is sent only to the listed app's own
 * package signed with its certificate: never to whichever app claims the callback link (a chooser on Android 11 and
 * lower, or an unverified link).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FirstPartyCallbackTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val pm = context.packageManager
    private val wavesCert = Signature(ByteArray(64) { 7 })
    private val waves = FirstPartyApps.WAVES.copy(androidCertSha256 = listOf(sha256(wavesCert)))
    private val answer = "https://ecency.com/waves-signin?status=success&username=alice&code=c"

    private fun sha256(s: Signature) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Waves's activity for its callback link, as its manifest would declare it. */
    private fun handleCallback(withDefault: Boolean = true) {
        val activity = android.content.ComponentName("com.ecency.waves", if (withDefault) "com.ecency.waves.MainActivity" else "com.ecency.waves.OtherActivity")
        shadowOf(pm).addActivityIfNotPresent(activity)
        shadowOf(pm).addIntentFilterForActivity(
            activity,
            android.content.IntentFilter(android.content.Intent.ACTION_VIEW).apply {
                if (withDefault) addCategory(android.content.Intent.CATEGORY_DEFAULT)
                addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
                addDataAuthority("ecency.com", null)
                addDataPath("/waves-signin", android.os.PatternMatcher.PATTERN_LITERAL)
            },
        )
    }

    private fun install(signature: Signature) {
        shadowOf(pm).installPackage(
            PackageInfo().apply {
                packageName = "com.ecency.waves"
                @Suppress("DEPRECATION")
                signatures = arrayOf(signature)
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    signingInfo = android.content.pm.SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
                }
            },
        )
    }

    @Test
    fun anAnswerGoesOnlyToTheListedPackageSignedWithItsCertificate() = checkSigner()

    /** Android 8 (API 27): the certificate is read from the package's signatures. */
    @Test
    @Config(sdk = [27])
    fun theSignerIsCheckedBeforeAndroid9Too() = checkSigner()

    private fun checkSigner() {
        assertNull("not installed: no one gets the code", FirstPartyCallback.intent(pm, answer, listOf(waves)))
        install(Signature(ByteArray(64) { 9 }))
        assertNull("another signer under the package name", FirstPartyCallback.intent(pm, answer, listOf(waves)))
        install(wavesCert)
        assertNull("the right signer but no activity for the callback link (an older Waves)", FirstPartyCallback.intent(pm, answer, listOf(waves)))
        handleCallback(withDefault = false)
        assertNull("a filter without DEFAULT, which startActivity never matches", FirstPartyCallback.intent(pm, answer, listOf(waves)))
        handleCallback()
        val intent = checkNotNull(FirstPartyCallback.intent(pm, answer, listOf(waves)))
        assertEquals("com.ecency.waves", intent.`package`)
        assertNull("no certificate listed: no answer", FirstPartyCallback.intent(pm, answer, listOf(waves.copy(androidCertSha256 = emptyList()))))
    }

    /** A package signed by two keys is the listed app only when both are its own. */
    @Test
    fun everySignerMustBeListed() {
        val other = Signature(ByteArray(64) { 9 })
        shadowOf(pm).installPackage(
            PackageInfo().apply {
                packageName = "com.ecency.waves"
                @Suppress("DEPRECATION")
                signatures = arrayOf(wavesCert, other)
                signingInfo = android.content.pm.SigningInfo().also { shadowOf(it).setSignatures(arrayOf(wavesCert, other)) }
            },
        )
        handleCallback()
        assertNull(FirstPartyCallback.intent(pm, answer, listOf(waves)))
        val both = waves.copy(androidCertSha256 = listOf(sha256(wavesCert), sha256(other)))
        assertEquals("com.ecency.waves", checkNotNull(FirstPartyCallback.intent(pm, answer, listOf(both))).`package`)
    }

    /** The shipped Waves entry lists its Play app signing certificate, so a real Waves install can be answered. */
    @Test
    fun wavesListsItsSigningCertificate() {
        val certs = FirstPartyApps.WAVES.androidCertSha256
        assertEquals(1, certs.size)
        certs.forEach { assertEquals(it, true, Regex("^[0-9a-f]{64}$").matches(it.replace(":", "").lowercase())) }
    }

    @Test
    fun otherCallbacksOpenAsBefore() {
        val intent = checkNotNull(FirstPartyCallback.intent(pm, "otherapp://done?status=success", listOf(waves)))
        assertNull(intent.`package`)
    }
}
