package com.piagent.launcher.services

import com.piagent.launcher.settings.PiSettings
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.Alarm
import com.intellij.util.messages.MessageBusConnection
import java.util.concurrent.ConcurrentHashMap

/**
 * Watches for file changes made by Pi.
 * - Auto-opens modified files in the editor
 * - Shows notification when Pi finishes modifying files
 *
 * IMPORTANT: VFS events are delivered on the EDT inside a write action. Opening an editor
 * synchronously from the listener deadlocks/blocks the IDE (see PiFileWatcher.kt crash reports),
 * so all editor work is debounced and deferred with [Alarm].
 */
@Service(Service.Level.PROJECT)
class PiFileWatcher(private val project: Project) : Disposable {

    private val logger = Logger.getInstance(PiFileWatcher::class.java)
    private val modifiedFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pendingFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val openAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)

    @Volatile
    private var isWatching = false

    private var connection: MessageBusConnection? = null

    fun startWatching() {
        if (isWatching) return
        isWatching = true
        modifiedFiles.clear()
        pendingFiles.clear()

        // Disconnect previous listener if any
        connection?.disconnect()

        connection = project.messageBus.connect(this).also { conn ->
            conn.subscribe(
                VirtualFileManager.VFS_CHANGES,
                object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) {
                        if (!isWatching) return
                        val projectPath = project.basePath ?: return
                        val autoOpen = PiSettings.getInstance().state.autoOpenFiles
                        var hasPending = false

                        for (event in events) {
                            if (event !is VFileContentChangeEvent) continue
                            val file = event.file
                            if (!file.isValid || file.isDirectory) continue

                            val path = file.path
                            if (!path.startsWith(projectPath)) continue
                            if (isIgnored(path, projectPath)) continue

                            modifiedFiles.add(path)

                            if (autoOpen && pendingFiles.size < MAX_PENDING_FILES && pendingFiles.add(path)) {
                                hasPending = true
                            }
                        }

                        if (hasPending) {
                            // Coalesce bursts of changes into a single open pass.
                            openAlarm.cancelAllRequests()
                            openAlarm.addRequest({ openPendingFiles() }, OPEN_DELAY_MS)
                        }
                    }
                }
            )
        }

        logger.info("Pi file watcher started")
    }

    fun stopWatching() {
        isWatching = false
        openAlarm.cancelAllRequests()
        connection?.disconnect()
        connection = null
        pendingFiles.clear()

        val settings = PiSettings.getInstance().state
        if (settings.showNotifications && modifiedFiles.isNotEmpty()) {
            showCompletionNotification()
        }

        modifiedFiles.clear()
    }

    /** Runs on the EDT, outside of the VFS write action, after the change burst settled. */
    private fun openPendingFiles() {
        if (!isWatching || project.isDisposed || !PiSettings.getInstance().state.autoOpenFiles) {
            pendingFiles.clear()
            return
        }

        val paths = pendingFiles.toList()
        pendingFiles.clear()
        if (paths.isEmpty()) return

        val editorManager = FileEditorManager.getInstance(project)
        val alreadyOpen = editorManager.openFiles.mapTo(HashSet()) { it.path }
        var opened = 0

        for (path in paths) {
            if (!isWatching || opened >= MAX_FILES_PER_BATCH) break
            if (path in alreadyOpen) continue

            val file = LocalFileSystem.getInstance().findFileByPath(path) ?: continue
            if (!file.isValid) continue

            try {
                editorManager.openFile(file, false)
                opened++
            } catch (e: Exception) {
                logger.warn("Failed to open $path: ${e.message}")
            }
        }
    }

    private fun isIgnored(path: String, projectPath: String): Boolean {
        val relative = path.removePrefix(projectPath).removePrefix("/")
        if (relative.isEmpty()) return true
        return relative.split('/').any { it in IGNORED_DIRS }
    }

    private fun showCompletionNotification() {
        val count = modifiedFiles.size
        val message = if (count == 1) {
            "Pi modified 1 file"
        } else {
            "Pi modified $count files"
        }

        NotificationGroupManager.getInstance()
            .getNotificationGroup("Pi Agent")
            .createNotification(message, NotificationType.INFORMATION)
            .notify(project)
    }

    override fun dispose() {
        stopWatching()
    }

    companion object {
        private const val OPEN_DELAY_MS = 600L
        private const val MAX_PENDING_FILES = 200
        private const val MAX_FILES_PER_BATCH = 10

        private val IGNORED_DIRS = setOf(
            ".git", ".hg", ".svn", ".idea", ".gradle", ".venv", "venv", "env",
            "__pycache__", ".mypy_cache", ".pytest_cache", ".ruff_cache", ".tox",
            "node_modules", "target", "build", "dist", ".next", ".nuxt"
        )

        fun getInstance(project: Project): PiFileWatcher = project.service()
    }
}