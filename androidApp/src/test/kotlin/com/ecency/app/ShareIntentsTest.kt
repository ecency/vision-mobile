package com.ecency.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Parcel
import android.os.Parcelable
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A value only the app that sent it can unpack: here it has no CREATOR, on a phone this app does not have the class. */
@Suppress("ParcelCreator")
class TheirOwn : Parcelable {
    override fun describeContents() = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeInt(1)
}

/** This intent as it arrives from another app: its extras are still packed. */
fun Intent.fromAnotherApp(): Intent {
    val parcel = Parcel.obtain()
    writeToParcel(parcel, 0)
    parcel.setDataPosition(0)
    return Intent.CREATOR.createFromParcel(parcel).also { parcel.recycle() }
}

/** What other apps put into a share, before Android 13 (which reads a list without a look at what is in it) and after. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class ShareIntentsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val photo = Uri.parse("content://media.example/photos/1")

    private fun send(action: String = Intent.ACTION_SEND) = Intent(action).setType("image/*").putExtra(Intent.EXTRA_TEXT, "a text")

    /** The texts and pictures taken from [intent], or how reading it failed. */
    private fun taken(intent: Intent): Any? = runCatching { ShareIntents.parse(context, intent)?.let { it.texts to it.images } }.getOrElse { "failed: $it" }

    @Test
    fun aShareOfSomethingElseThanPicturesIsReadForWhatItHas() {
        val texts = send(Intent.ACTION_SEND_MULTIPLE).putStringArrayListExtra(Intent.EXTRA_STREAM, arrayListOf("a", "b"))
        assertEquals(listOf("a text") to emptyList<Uri>(), taken(texts))
        val pictures = send(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(photo))
        assertEquals(listOf("a text") to listOf(photo), taken(pictures))
        assertEquals(listOf("a text") to emptyList<Uri>(), taken(send().putExtra(Intent.EXTRA_STREAM, "a")))
    }

    @Test
    fun aPictureThatCannotBeUnpackedIsNoPicture() {
        val shared = send().putExtra(Intent.EXTRA_STREAM, TheirOwn()).fromAnotherApp()
        // before Android 13 everything is unpacked at once, so the text is lost with it
        assertEquals(if (android.os.Build.VERSION.SDK_INT >= 33) listOf("a text") to emptyList<Uri>() else null, taken(shared))
    }

    @Test
    fun onlyPicturesOfOtherAppsAreTaken() {
        val own = "${context.packageName}.editorfiles"
        assertEquals(emptyList<String>(), listOf(own, own.uppercase()).filter { ShareIntents.acceptable(context, Uri.parse("content://$it/camera/x.jpg")) })
        assertNull(ShareIntents.parse(context, Intent(Intent.ACTION_SEND).setType("image/*").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://$own/camera/x.jpg"))))
        // a picture from the work profile names the profile as well
        assertEquals(true, ShareIntents.acceptable(context, Uri.parse("content://10@media.example/photos/1")))
    }
}
