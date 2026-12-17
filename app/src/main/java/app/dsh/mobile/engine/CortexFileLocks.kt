package app.dsh.mobile.engine

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/**
 * fcntl locks on dpkg's lock files.
 *
 * Borrowed from Cortex v1.28.0 (`FileLocks.kt`, Apache-2.0) so the app's
 * rootfs mutation never races a running apt/dpkg. The lock is held only while
 * the development overlay is unlocked into the dpkg database.
 */
internal class CortexFileLocks private constructor(
    private val files: List<RandomAccessFile>,
    private val locks: List<FileLock>,
) : AutoCloseable {
    override fun close() {
        locks.forEach { runCatching { it.release() } }
        files.forEach { runCatching { it.close() } }
    }

    companion object {
        fun tryLock(paths: List<File>): CortexFileLocks? {
            val files = mutableListOf<RandomAccessFile>()
            val locks = mutableListOf<FileLock>()
            try {
                for (path in paths) {
                    path.parentFile?.mkdirs()
                    val raf = RandomAccessFile(path, "rw")
                    files.add(raf)
                    val lock = try {
                        raf.channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    }
                    if (lock == null) {
                        CortexFileLocks(files, locks).close()
                        return null
                    }
                    locks.add(lock)
                }
            } catch (_: IOException) {
                CortexFileLocks(files, locks).close()
                return null
            }
            return CortexFileLocks(files, locks)
        }
    }
}
