package io.github.feignaine.graxear

import java.io.File

private val fileLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

/**
 * Writes the whole text to a temporary file and then swaps it in, one writer per file at a time: two saves at once,
 * or the phone switching off in the middle, must not leave a half-written file (and lost songs) behind.
 */
fun File.writeSafely(text: String) {
    synchronized(fileLocks.getOrPut(absolutePath) { Any() }) {
        parentFile?.mkdirs()
        val temp = File(path + ".tmp")
        temp.writeText(text)
        if (!temp.renameTo(this)) {
            writeText(text)
            temp.delete()
        }
    }
}
