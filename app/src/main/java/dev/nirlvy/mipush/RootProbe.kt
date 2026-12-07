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
        val fd = Os.open(path, O_RDONLY or O_NOFOLLOW or O_CLOEXEC or O_NONBLOCK, 0)
        return try { ParcelFileDescriptor.dup(fd).use(block) } finally { Os.close(fd) }
    }

    private fun ownedDirectory(dir: ParcelFileDescriptor, uid: Int): Boolean {
        val stat = Os.fstat(dir.fileDescriptor)
        return S_ISDIR(stat.st_mode) && stat.st_uid == uid
    }

    private fun readApp(path: String, uid: Int): Finding = opened(path) { app ->
        if (!ownedDirectory(app, uid)) return Finding.ACCESS
        val appRef = "/proc/self/fd/${app.fd}"
        try {
            opened("$appRef/shared_prefs") { prefs ->
                if (!ownedDirectory(prefs, uid)) return Finding.ACCESS
                val dir = "/proc/self/fd/${prefs.fd}"
                if (hasBackup(dir)) return Finding.BACKUP
                val result = opened("$dir/mipush.xml") { file ->
                    val stat = Os.fstat(file.fileDescriptor)
                    if (!S_ISREG(stat.st_mode) || stat.st_uid != uid || stat.st_nlink != 1L) return Finding.ACCESS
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
            if (error.errno == ENOENT) Finding.MISSING else Finding.ACCESS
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
