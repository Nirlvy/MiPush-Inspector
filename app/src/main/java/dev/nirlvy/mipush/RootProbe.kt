package dev.nirlvy.mipush

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.*
import android.util.Xml
import java.io.FileDescriptor
import java.io.FileOutputStream

private const val MAX_BYTES = 256 * 1024
private val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")

/** Invoked with app_process. The protocol carries package coordinates in and enum names out. */
object RootProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        if (Os.getuid() != 0) return
        val output = FileOutputStream(FileDescriptor.out).bufferedWriter()
        output.write("READY\n")
        output.flush()
        System.`in`.bufferedReader().forEachLine { line ->
            val fields = line.split('\t')
            if (fields.size != 3) return@forEachLine
            val pkg = fields[0]
            val uid = fields[1].toIntOrNull() ?: return@forEachLine
            if (uid < 0 || !packageNamePattern.matches(pkg)) return@forEachLine
            val base = when (fields[2]) {
                "CE" -> "/data/user"
                "DE" -> "/data/user_de"
                else -> return@forEachLine
            }
            val result = try {
                readApp("$base/${uid / 100000}/$pkg", uid)
            } catch (error: ErrnoException) {
                classifyError(error, Finding.DIRECTORY_MISSING)
            } catch (_: Exception) {
                Finding.ACCESS
            }
            output.write("$pkg\t${result.name}\n")
            output.flush()
        }
    }

    // Hold each directory open while traversing its children. Reject app-controlled links,
    // special files and unexpected owners before reading any contents.
    private inline fun <T> opened(path: String, block: (ParcelFileDescriptor) -> T): T {
        val fd = Os.open(path, O_RDONLY or O_NOFOLLOW or O_NONBLOCK, 0)
        return try { ParcelFileDescriptor.dup(fd).use(block) } finally { Os.close(fd) }
    }

    private fun classifyError(error: ErrnoException, missing: Finding): Finding = when (error.errno) {
        ENOENT -> missing
        EACCES, EPERM -> Finding.DENIED
        ELOOP, ENOTDIR -> Finding.UNSAFE_TYPE
        else -> Finding.ACCESS
    }

    private fun directoryProblem(dir: ParcelFileDescriptor, uid: Int): Finding? {
        val stat = Os.fstat(dir.fileDescriptor)
        return when {
            !S_ISDIR(stat.st_mode) -> Finding.UNSAFE_TYPE
            stat.st_uid != uid -> Finding.OWNER_MISMATCH
            else -> null
        }
    }

    private fun readApp(path: String, uid: Int): Finding = opened(path) { app ->
        directoryProblem(app, uid)?.let { return it }
        val appRef = "/proc/self/fd/${app.fd}"
        try {
            opened("$appRef/shared_prefs") { prefs ->
                directoryProblem(prefs, uid)?.let { return it }
                val dir = "/proc/self/fd/${prefs.fd}"
                if (hasBackup(dir)) return Finding.BACKUP
                val result = opened("$dir/mipush.xml") { file ->
                    val stat = Os.fstat(file.fileDescriptor)
                    if (!S_ISREG(stat.st_mode) || stat.st_nlink != 1L) return Finding.UNSAFE_TYPE
                    if (stat.st_uid != uid) return Finding.OWNER_MISMATCH
                    if (stat.st_size !in 1L..MAX_BYTES.toLong()) return Finding.FORMAT
                    val bytes = ByteArray(stat.st_size.toInt())
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = Os.read(file.fileDescriptor, bytes, offset, bytes.size - offset)
                        if (count <= 0) return Finding.FORMAT
                        offset += count
                    }
                    if (Os.read(file.fileDescriptor, ByteArray(1), 0, 1) != 0) return Finding.FORMAT
                    inspectPreferences(bytes.inputStream(), Xml.newPullParser())
                }
                if (hasBackup(dir)) Finding.BACKUP else result
            }
        } catch (error: ErrnoException) {
            classifyError(error, Finding.MISSING)
        }
    }

    private fun hasBackup(dir: String): Boolean = try {
        Os.lstat("$dir/mipush.xml.bak")
        true
    } catch (error: ErrnoException) {
        if (error.errno != ENOENT) throw error
        false
    }
}
