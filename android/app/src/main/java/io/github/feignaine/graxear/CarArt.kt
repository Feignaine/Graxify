package io.github.feignaine.graxear

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Covers for Android Auto, which cannot open the phone's album art or web pictures itself. It hands out only pictures
 * that [uri] was made for: an address other apps make up leads nowhere.
 */
class CarArt : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = context ?: throw FileNotFoundException()
        val name = uri.lastPathSegment?.takeIf { Name.matches(it) } ?: throw FileNotFoundException()
        if (mode != "r") throw FileNotFoundException("read only")
        val file = File(File(context.cacheDir, "car-art"), "$name.jpg")
        if (!file.exists()) {
            val source = sources[name] ?: throw FileNotFoundException()
            val picture = runBlocking {
                withTimeoutOrNull(10_000) {
                    context.imageLoader.execute(ImageRequest.Builder(context).data(source).size(320).allowHardware(false).build()).drawable
                }
            } ?: throw FileNotFoundException()
            file.parentFile?.mkdirs()
            val temporary = File.createTempFile("art", null, file.parentFile)
            temporary.outputStream().use { picture.toBitmap().compress(Bitmap.CompressFormat.JPEG, 88, it) }
            if (!temporary.renameTo(file)) temporary.delete()
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = "image/jpeg"
    override fun query(uri: Uri, columns: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0

    companion object {
        private val Name = Regex("[0-9a-f]{32}")
        private val sources = ConcurrentHashMap<String, Uri>()

        fun uri(context: Context, picture: Uri): Uri {
            val name = MessageDigest.getInstance("SHA-256").digest(picture.toString().toByteArray())
                .take(16).joinToString("") { "%02x".format(it) }
            sources[name] = picture
            return Uri.parse("content://" + context.packageName + ".carart/" + name)
        }
    }
}
