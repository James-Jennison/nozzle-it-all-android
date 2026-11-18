package com.nozzleitall.companion.jobs

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

/** The folder is opened and synced by the system calls themselves, as the desktop does. */
val androidDirectorySync = DirectorySync { dir ->
    try {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try {
            // What was opened must be a folder: syncing a plain file would say nothing about the rename.
            if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) return@DirectorySync false
            // A file system with no folder sync has nothing more to offer; any other failure is one.
            try { Os.fsync(fd); true } catch (e: ErrnoException) { e.errno == OsConstants.EINVAL }
        } finally { try { Os.close(fd) } catch (_: ErrnoException) { } }
    } catch (e: ErrnoException) { false }
}
