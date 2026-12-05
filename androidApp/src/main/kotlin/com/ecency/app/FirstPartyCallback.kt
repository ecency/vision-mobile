package com.ecency.app

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.ecency.core.auth.FirstPartyApp
import com.ecency.core.auth.FirstPartyApps
import java.security.MessageDigest

/**
 * #3641: how an answer to another app's callback is opened. Android cannot tell which app asked for a sign-in code,
 * and on Android 11 and lower (or while the callback link is not verified) any app that claims the link would be
 * offered it. So an answer to a listed app's callback goes only to that app's package, and only when the installed
 * package is signed with the app's own certificate; otherwise it is not opened at all.
 */
internal object FirstPartyCallback {
    /** The intent that opens [url], or null when it must not be opened. */
    fun intent(pm: PackageManager, url: String, apps: List<FirstPartyApp> = FirstPartyApps.ALL): Intent? {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
        val app = apps.firstOrNull { it.isAnswer(url) } ?: return view
        if (!signedBy(pm, app.androidPackage, app.androidCertSha256)) return null
        view.setPackage(app.androidPackage)
        // the app must also open its callback link (an older build without the handler would lose the answer), with a
        // filter startActivity matches (DEFAULT, as every implicit start needs)
        @Suppress("DEPRECATION")
        if (pm.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY).isEmpty()) return null
        return view
    }

    private fun signedBy(pm: PackageManager, pkg: String, digests: List<String>): Boolean {
        if (digests.isEmpty()) return false
        return try {
            // the current signers (not past ones a rotation left behind); each must be listed
            val signers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
            }.orEmpty()
            val listed = digests.map { it.replace(":", "").lowercase() }
            signers.isNotEmpty() && signers.all { sha256(it.toByteArray()) in listed }
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
