package dev.nirlvy.mipush

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.*
import android.util.Xml
import java.io.BufferedWriter
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

private const val MAX_BYTES = 256 * 1024

/** Invoked with app_process. Replies contain findings and metadata, never credential values. */
object RootProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        if (Os.getuid() != 0) return
        val clear = when {
            args.isEmpty() -> false
            args.size == 1 && args[0] == "clear" -> true
            else -> return
        }
        val output = FileOutputStream(FileDescriptor.out).bufferedWriter()
        output.write("READY\n")
        output.flush()
        val input = System.`in`.bufferedReader()
        if (clear) input.readLine()?.let { reply(it, output, clear = true) }
        else input.forEachLine { reply(it, output, clear = false) }
    }

    private fun reply(line: String, output: BufferedWriter, clear: Boolean) {
        val fields = line.split('\t')
        if (fields.size != 3) return
        val pkg = fields[0]
        val uid = fields[1].toIntOrNull() ?: return
        if (uid < 0 || !packageNamePattern.matches(pkg)) return
        val base = when (fields[2]) {
            "CE" -> "/data/user"
            "DE" -> "/data/user_de"
            else -> return
        }
        val path = "$base/${uid / 100000}/$pkg"
        if (clear) {
            val result = clearApp(pkg, path, uid)
            output.write("$pkg\t${result.status.name}\t${result.removedCount}")
            if (result.detail.isNotEmpty()) output.write("\t${result.detail}")
        } else {
            val result = try {
                readApp(path, uid)
            } catch (error: ErrnoException) {
                Observation(classifyError(error, Finding.DIRECTORY_MISSING))
            } catch (_: Exception) {
                Observation(Finding.ACCESS)
            }
            output.write("$pkg\t${result.finding.name}")
            result.prefsModifiedAtMillis?.let { output.write("\t$it") }
        }
        output.write("\n")
        output.flush()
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

    private fun readApp(path: String, uid: Int): Observation = opened(path) { app ->
        directoryProblem(app, uid)?.let { return Observation(it) }
        val appRef = "/proc/self/fd/${app.fd}"
        try {
            opened("$appRef/shared_prefs") { prefs ->
                directoryProblem(prefs, uid)?.let { return Observation(it) }
                val dir = "/proc/self/fd/${prefs.fd}"
                if (hasBackup(dir)) return Observation(Finding.BACKUP)
                val result = opened("$dir/mipush.xml") { file ->
                    val stat = Os.fstat(file.fileDescriptor)
                    if (!S_ISREG(stat.st_mode) || stat.st_nlink != 1L) return Observation(Finding.UNSAFE_TYPE)
                    if (stat.st_uid != uid) return Observation(Finding.OWNER_MISMATCH)
                    if (stat.st_size == 0L) return Observation(Finding.EMPTY_FILE)
                    if (stat.st_size > MAX_BYTES.toLong()) return Observation(Finding.TOO_LARGE)
                    if (stat.st_size < 0L) return Observation(Finding.FORMAT)
                    val mtimeMillis = stat.st_mtime.takeIf { it > 0L && it <= Long.MAX_VALUE / 1000L }
                        ?.times(1000L)
                    val bytes = ByteArray(stat.st_size.toInt())
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = Os.read(file.fileDescriptor, bytes, offset, bytes.size - offset)
                        if (count <= 0) return Observation(Finding.FORMAT)
                        offset += count
                    }
                    if (Os.read(file.fileDescriptor, ByteArray(1), 0, 1) != 0) return Observation(Finding.FORMAT)
                    val finding = inspectPreferences(bytes.inputStream(), Xml.newPullParser())
                    Observation(finding, mtimeMillis.takeIf { finding.registration == Registration.HISTORY })
                }
                if (hasBackup(dir)) Observation(Finding.BACKUP) else result
            }
        } catch (error: ErrnoException) {
            Observation(classifyError(error, Finding.MISSING))
        }
    }

    private fun hasBackup(dir: String): Boolean = try {
        Os.lstat("$dir/mipush.xml.bak")
        true
    } catch (error: ErrnoException) {
        if (error.errno != ENOENT) throw error
        false
    }

    private fun clearError(error: Exception, missing: ClearStatus = ClearStatus.ACCESS): ClearStatus =
        when ((error as? ErrnoException)?.errno) {
            ENOENT -> missing
            EACCES, EPERM -> ClearStatus.DENIED
            ELOOP, ENOTDIR -> ClearStatus.UNSAFE_TYPE
            else -> ClearStatus.ACCESS
        }

    private fun clearApp(pkg: String, path: String, uid: Int): ClearResponse {
        if (pkg == XMSF) return ClearResponse(pkg, ClearStatus.FORBIDDEN, 0)
        return try {
            opened(path) { app ->
                directoryProblem(app, uid)?.let { return ClearResponse(pkg, ClearStatus.valueOf(it.name), 0) }
                val appRef = "/proc/self/fd/${app.fd}"
                try {
                    opened("$appRef/shared_prefs") { prefs ->
                        directoryProblem(prefs, uid)?.let {
                            return ClearResponse(pkg, ClearStatus.valueOf(it.name), 0)
                        }
                        clearFiles(pkg, prefs.fd, uid)
                    }
                } catch (error: Exception) {
                    ClearResponse(pkg, clearError(error, ClearStatus.ALREADY_ABSENT), 0)
                }
            }
        } catch (error: Exception) {
            ClearResponse(pkg, clearError(error, ClearStatus.DIRECTORY_MISSING), 0)
        }
    }

    private fun clearFiles(pkg: String, prefsFd: Int, uid: Int): ClearResponse {
        val dir = "/proc/self/fd/$prefsFd"
        val present = mutableListOf<String>()
        for (name in listOf("mipush.xml", "mipush.xml.bak")) {
            try {
                opened("$dir/$name") { file ->
                    val stat = Os.fstat(file.fileDescriptor)
                    if (!S_ISREG(stat.st_mode) || stat.st_nlink != 1L) {
                        return ClearResponse(pkg, ClearStatus.UNSAFE_TYPE, 0)
                    }
                    if (stat.st_uid != uid) return ClearResponse(pkg, ClearStatus.OWNER_MISMATCH, 0)
                }
                present.add(name)
            } catch (error: ErrnoException) {
                if (error.errno != ENOENT) return ClearResponse(pkg, clearError(error), 0)
            }
        }

        // Reference the parent's open descriptor via /proc/<pid>/fd so child closeDescriptors() before chdir() cannot invalidate it.
        val childDir = File("/proc/${Os.getpid()}/fd/$prefsFd")
        var removed = 0
        for (name in present) {
            when (val failure = unlinkFile(dir, childDir, name)) {
                null -> removed++
                ClearStatus.ALREADY_ABSENT -> continue
                else -> {
                    val status = if (removed > 0) ClearStatus.PARTIAL else failure
                    val detail = if (removed > 0) failure.name else ""
                    return ClearResponse(pkg, status, removed, detail)
                }
            }
        }
        return ClearResponse(pkg, if (removed > 0) ClearStatus.CLEARED else ClearStatus.ALREADY_ABSENT, removed)
    }

    // Invoke POSIX unlink(2) relative to the pinned shared_prefs descriptor so a swapped directory is never removed.
    private fun unlinkFile(dir: String, childDir: File, name: String): ClearStatus? {
        val process = try {
            ProcessBuilder("/system/bin/unlink", name)
                .directory(childDir)
                .redirectOutput(File("/dev/null"))
                .redirectError(File("/dev/null"))
                .start()
        } catch (_: Exception) {
            return ClearStatus.ACCESS
        }
        val finished = try {
            process.waitFor(5, TimeUnit.SECONDS)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        if (finished && process.exitValue() == 0) return null
        return try {
            val stat = Os.lstat("$dir/$name")
            if (S_ISDIR(stat.st_mode)) ClearStatus.UNSAFE_TYPE else ClearStatus.ACCESS
        } catch (error: ErrnoException) {
            if (error.errno == ENOENT) ClearStatus.ALREADY_ABSENT else clearError(error)
        }
    }
}
