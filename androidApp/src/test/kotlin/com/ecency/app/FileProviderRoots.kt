package com.ecency.app

import androidx.core.content.FileProvider

/**
 * FileProvider remembers its folders per authority for the life of the process, while Robolectric gives every test its
 * own: without this a capture's file is outside the folders another test left, and the camera does not open. For `@Before`.
 */
internal fun clearFileProviderRoots() {
    val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null)
    synchronized(cache!!) { (cache as MutableMap<*, *>).clear() }
}
