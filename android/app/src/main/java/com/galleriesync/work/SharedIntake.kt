package com.galleriesync.work

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/**
 * A photo or video the user handed to the app explicitly - shared from another
 * app or picked in the system picker. The URI grant belongs to the activity's
 * intent, not to a worker that may run later, so the bytes are copied into the
 * cache first; the worker then treats the copy like any gallery item.
 */
object SharedIntake {

    data class Item(val path: String, val name: String, val mimeType: String)

    fun copy(context: Context, uri: Uri): Item? = runCatching {
        val resolver = context.contentResolver
        val mimeType = resolver.getType(uri) ?: "image/jpeg"
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            ?: "shared-${System.currentTimeMillis()}.${if (mimeType.startsWith("video/")) "mp4" else "jpg"}"

        val directory = File(context.cacheDir, "shared").apply { mkdirs() }
        val target = File(directory, "${System.currentTimeMillis()}-$name")
        resolver.openInputStream(uri)!!.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }

        Item(target.absolutePath, name, mimeType)
    }.getOrNull()
}
