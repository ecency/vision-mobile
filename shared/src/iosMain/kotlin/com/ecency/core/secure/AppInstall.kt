package com.ecency.core.secure

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.NSDictionary
import platform.Foundation.NSFileCreationDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSOrderedDescending
import platform.Foundation.NSUserDefaults
import platform.Foundation.compare
import platform.Foundation.dictionaryWithContentsOfFile
import platform.posix.ENOENT
import platform.posix.F_OK
import platform.posix.access
import platform.posix.errno

/**
 * This installation of the app, by what its earlier runs left in its data folder: the Keychain outlives an uninstall, the
 * folder does not. A process that was started before the first unlock after a restart can read its settings as empty for as
 * long as it runs, so they are believed only when they say yes. The folder is asked too, and only what is not there for
 * certain counts as missing.
 */
@OptIn(ExperimentalForeignApi::class)
class AppInstall(home: String, private val defaults: NSUserDefaults, domain: String) {
    /** The app's own folder and settings. */
    constructor() : this(NSHomeDirectory(), NSUserDefaults.standardUserDefaults, NSBundle.mainBundle.bundleIdentifier.orEmpty())

    private val library = "$home/Library"
    private val settingsFile = "$library/Preferences/$domain.plist"

    /** False only when no earlier run of this installation left [mark]. */
    internal fun isMarked(mark: String): Boolean = defaults.boolForKey(mark) || mayExist("$library/$mark") || settingsFileMayHold(mark)

    /** The versions before the mark's own file left it in the settings alone. A file that is there and does not read may hold it. */
    private fun settingsFileMayHold(mark: String): Boolean {
        if (!mayExist(settingsFile)) return false
        val settings = NSDictionary.dictionaryWithContentsOfFile(settingsFile) ?: return true
        return settings.containsKey(mark)
    }

    /** The folder was made after [date], so what was written by then is another installation's; false when it does not say. */
    internal fun isNewerThan(date: NSDate): Boolean {
        val made = NSFileManager.defaultManager.attributesOfItemAtPath(library, error = null)?.get(NSFileCreationDate) as? NSDate
        return made?.compare(date) == NSOrderedDescending
    }

    /** Leaves [mark] for the next start, twice. A full disk may refuse both: that start then goes by [isNewerThan]. */
    internal fun mark(mark: String) {
        if (!mayExist("$library/$mark")) NSFileManager.defaultManager.createFileAtPath("$library/$mark", contents = null, attributes = null)
        defaults.setBool(true, forKey = mark)
    }

    private fun mayExist(path: String): Boolean = access(path, F_OK) == 0 || errno != ENOENT
}

/** What the install check did with entries it found without any mark of an earlier run ([KeychainSecureStore.wipeIfFreshInstall]). */
enum class InstallFinding {
    /** An earlier installation's: removed. */
    WIPED,

    /** Written since this installation began: its marks are lost, the entries stay. */
    KEPT_UNMARKED,
}
