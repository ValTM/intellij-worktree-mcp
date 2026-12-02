package local.worktree

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

internal data class WorktreeStatusSnapshot(
    val entry: GitWorktree,
    val status: WorktreeDisplayStatus? = null,
    val failure: String? = null,
    val localLoading: Boolean = false,
)

internal data class WorktreeInventorySnapshot(
    val entries: List<GitWorktree>,
    val error: String?,
    val version: Long,
    val rows: List<WorktreeStatusSnapshot> = entries.map { WorktreeStatusSnapshot(it) },
    val refreshing: Boolean = false,
    val refreshFailure: String? = null,
) {
    fun removalCandidates(projectDirectories: Collection<String>): List<WorktreeRemovalCandidate> = rows.map { row ->
        WorktreeRemovalCandidate(row.entry, row.status, WorktreeRemovalPolicy.overlaps(row.entry.directory, projectDirectories), row.failure ?: error)
    }
}

@Service(Service.Level.APP)
internal class WorktreeInventoryService(private val scope: CoroutineScope) {
    private val inventories = mutableMapOf<Path, WorktreeInventory>()
    private val mutex = Mutex()

    suspend fun inventory(repository: String): WorktreeInventory {
        val common = withContext(Dispatchers.IO) {
            val supplied = Path.of(repository)
            require(supplied.isAbsolute) { "Repository directory must be absolute" }
            val directory = supplied.toRealPath()
            require(Files.isDirectory(directory)) { "Repository path is not a directory: $repository" }
            Path.of(GitWorktrees.git(directory, "rev-parse", "--path-format=absolute", "--git-common-dir")
                .removeSuffix("\n")).toRealPath()
        }
        return mutex.withLock {
            inventories.getOrPut(common) {
                // The common directory survives removal of the checkout that first opened a panel.
                WorktreeInventory(scope, { GitWorktrees.discover(common.toString()) }) { changed ->
                    watchInventory(common, changed)
                }
            }
        }
    }
}

internal class WorktreeInventory(
    scope: CoroutineScope,
    private val discover: suspend () -> List<GitWorktree>,
    private val watch: suspend (() -> Unit) -> AutoCloseable,
) {
    private val state = MutableStateFlow<WorktreeInventorySnapshot?>(null)
    val snapshots: StateFlow<WorktreeInventorySnapshot?> = state.asStateFlow()
    private val versions = AtomicLong()
    private val metadataVersion = AtomicLong()
    private val inventoryMutex = Mutex()
    private val reviewMutex = Mutex()
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var pending: RefreshRequest? = null
    @Volatile private var statusProject: Project? = null

    private data class RefreshRequest(val version: Long, val inspect: Boolean, val invalidateCleanup: Boolean)
    private data class LocalInspection(val rows: List<WorktreeLocalStatus>, val metadataVersion: Long)

    init {
        scope.launch(Dispatchers.IO) {
            for (signal in changes) {
                if (synchronized(this@WorktreeInventory) { pending == null }) continue
                // A Git worktree operation writes several metadata files; read once per burst.
                delay(75)
                inventoryMutex.withLock {
                    val request = synchronized(this@WorktreeInventory) { pending.also { pending = null } } ?: return@withLock
                    val currentVersion = state.value?.version ?: 0
                    if (request.version > currentVersion || request.inspect || request.invalidateCleanup) {
                        val version = if (request.version > currentVersion) request.version else versions.incrementAndGet()
                        readInventory(version, request.inspect, request.invalidateCleanup)
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            state.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { observed ->
                if (observed) {
                    val registration = watch { metadataChanged() }
                    try {
                        requestRefresh() // Reconcile changes made while there were no observers.
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { registration.close() }
                    }
                }
            }
        }
        requestRefresh()
    }

    suspend fun refresh(): WorktreeInventorySnapshot {
        val version = requestRefresh()
        return snapshots.first { it != null && it.version >= version }!!
    }

    suspend fun current(project: Project? = null, repositoryDirectory: String? = null): WorktreeInventorySnapshot {
        if (project != null && repositoryDirectory != null && observeProject(project)) return refreshStatus(project, repositoryDirectory)
        return state.value ?: snapshots.first { it != null }!!
    }

    private fun observeProject(project: Project): Boolean = synchronized(this) {
        if (statusProject?.isDisposed == false) return@synchronized false
        statusProject = project
        project.messageBus.connect(project).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { repository ->
            if (state.value?.entries?.any { it.directory == repository.root.path } == true) metadataChanged()
        })
        true
    }

    suspend fun refreshStatus(project: Project, repositoryDirectory: String, fetch: Boolean = false): WorktreeInventorySnapshot {
        if (fetch) return refreshRemoteStatus(project, repositoryDirectory, fetch = true, cleanup = false)
        return withContext(Dispatchers.IO) {
            observeProject(project)
            inspectCurrent()
            state.value!!
        }
    }

    suspend fun refreshReviews(project: Project, repositoryDirectory: String): WorktreeInventorySnapshot =
        refreshRemoteStatus(project, repositoryDirectory, fetch = false, cleanup = false)

    suspend fun refreshCleanup(
        project: Project, repositoryDirectory: String, fetch: Boolean = false,
    ): WorktreeInventorySnapshot = refreshRemoteStatus(project, repositoryDirectory, fetch, cleanup = true)

    private suspend fun refreshRemoteStatus(
        project: Project, repositoryDirectory: String, fetch: Boolean, cleanup: Boolean,
    ): WorktreeInventorySnapshot = withContext(Dispatchers.IO) {
        observeProject(project)
        reviewMutex.withLock {
            val failure = if (fetch) {
                try {
                    WorktreeStatusReader.refresh(project, repositoryDirectory)
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (cancelled: ProcessCanceledException) {
                    throw cancelled
                } catch (error: Exception) {
                    "Fetch failed: ${error.message ?: "Remote refresh failed"}"
                }
            } else {
                if (!cleanup) WorktreeStatusReader.invalidateReviews(project)
                null
            }
            val local = inspectCurrent(invalidateCleanup = true)
            if (fetch) state.update { it?.copy(refreshFailure = failure) }
            // A partial or failed fetch cannot supply cleanup proof, but PR lookups are independent.
            readReviews(project, repositoryDirectory, local, cleanup = cleanup && failure == null)
            state.value!!
        }
    }

    fun removalCandidates(projectDirectories: Collection<String>): List<WorktreeRemovalCandidate> =
        state.value?.removalCandidates(projectDirectories).orEmpty()

    private suspend fun inspectCurrent(invalidateCleanup: Boolean = false): LocalInspection = inventoryMutex.withLock {
        val request = synchronized(this) { pending }
        val beforeMetadata = metadataVersion.get()
        val locals = readInventory(versions.incrementAndGet(), inspect = true, invalidateCleanup = invalidateCleanup || request?.invalidateCleanup == true)
        // A caller-owned inspection can satisfy already queued watchers, but never consume a newer event or a cancelled read.
        synchronized(this) { if (pending === request) pending = null }
        LocalInspection(locals, beforeMetadata)
    }

    private suspend fun readInventory(
        version: Long, inspect: Boolean, invalidateCleanup: Boolean = false,
    ): List<WorktreeLocalStatus> {
        val entries = try {
            discover()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (error: Exception) {
            val failure = error.message ?: error.javaClass.simpleName
            state.update { previous ->
                WorktreeInventorySnapshot(previous?.entries.orEmpty(), failure, version,
                    previous?.rows.orEmpty().map { row ->
                        val status = if (invalidateCleanup) row.status?.withoutCleanup() else row.status
                        row.copy(failure = failure, localLoading = false,
                            status = if (status?.reviewLoading == true) status.copy(reviewLoading = false) else status)
                    }, refreshFailure = previous?.refreshFailure)
            }
            return emptyList()
        }
        state.update { current ->
            val previous = current?.rows.orEmpty().associateBy { it.entry }
            WorktreeInventorySnapshot(entries, null, version, entries.map { entry ->
                val status = previous[entry]?.status
                WorktreeStatusSnapshot(entry, if (invalidateCleanup) status?.withoutCleanup() else status, localLoading = inspect)
            }, refreshing = inspect, refreshFailure = current?.refreshFailure)
        }
        if (!inspect) return emptyList()
        var completed = false
        try {
            return inspectRows(entries) { index, entry ->
                val local = WorktreeStatusReader.readLocal(entry)
                state.update { current ->
                    current?.copy(rows = current.rows.mapIndexed { rowIndex, row ->
                        if (rowIndex == index) row.copy(status = WorktreeStatusReader.retainReview(local.status, row.status), localLoading = false)
                        else row
                    })
                }
                local
            }.also { completed = true }
        } finally {
            state.update { current ->
                current?.copy(refreshing = false, rows = if (completed) current.rows else current.rows.map { it.copy(localLoading = false) })
            }
        }
    }

    private suspend fun readReviews(project: Project, repository: String, inspection: LocalInspection, cleanup: Boolean) {
        val candidates = inspection.rows.filter { local ->
            val entry = local.entry
            local.readable && if (cleanup) {
                !entry.main && !entry.bare && entry.locked == null && entry.prunable == null
            } else !entry.detached && entry.branch != null
        }
        if (candidates.isEmpty()) return
        val entries = candidates.mapTo(HashSet()) { it.entry }
        // A metadata change must not resurrect a proof computed against its previous inputs.
        updateReviews(entries) { it.copy(reviewLoading = true) }
        try {
            inspectRows(candidates) { _, local ->
                val review = WorktreeStatusReader.readReview(project, repository, local, cleanup)
                updateReviews(setOf(local.entry)) { current ->
                    val result = if (cleanup && metadataVersion.get() != inspection.metadataVersion) review.withoutCleanup() else review
                    val merged = WorktreeStatusReader.withReview(current, result)
                    if (merged.reviewError != null) WorktreeStatusReader.retainReview(merged, current) else merged
                }
            }
        } finally {
            updateReviews(entries) { if (it.reviewLoading) it.copy(reviewLoading = false) else it }
        }
    }

    private fun updateReviews(entries: Set<GitWorktree>, update: (WorktreeDisplayStatus) -> WorktreeDisplayStatus) {
        state.update { current -> current?.copy(rows = current.rows.map { row ->
            if (row.entry !in entries || row.failure != null || row.status == null || !row.status.localStatusKnown || row.status.error != null) row
            else row.copy(status = update(row.status))
        }) }
    }

    private suspend fun <T, R> inspectRows(entries: List<T>, read: suspend (Int, T) -> R): List<R> = coroutineScope {
        val permits = Semaphore(4)
        entries.mapIndexed { index, entry -> async { permits.withPermit { read(index, entry) } } }.awaitAll()
    }

    private fun metadataChanged() {
        metadataVersion.incrementAndGet()
        val inspect = statusProject?.isDisposed == false
        requestRefresh(inspect, invalidateCleanup = true)
    }

    private fun requestRefresh(inspect: Boolean = false, invalidateCleanup: Boolean = false): Long = synchronized(this) {
        val version = versions.incrementAndGet()
        pending = RefreshRequest(version, inspect || pending?.inspect == true, invalidateCleanup || pending?.invalidateCleanup == true)
        changes.trySend(Unit)
        version
    }
}

private suspend fun watchInventory(common: Path, changed: () -> Unit): AutoCloseable {
    val fileSystem = LocalFileSystem.getInstance()
    val connection = ApplicationManager.getApplication().messageBus.connect()
    val roots = mutableListOf<LocalFileSystem.WatchRequest>()
    val worktrees = common.resolve("worktrees")
    val refs = common.resolve("refs")
    val worktreeFiles = setOf("HEAD", "index", "gitdir", "commondir", "locked", "config.worktree")
    val sharedFiles = setOf("config", "packed-refs", "shallow")
    fun relevant(path: String): Boolean {
        val candidate = Path.of(path).normalize()
        if (common.startsWith(candidate)) return true
        val name = candidate.fileName?.toString() ?: return false
        if (name.endsWith(".lock")) return false
        return candidate.startsWith(refs) || candidate == worktrees || candidate.parent == worktrees ||
            (candidate.parent?.parent == worktrees && name in worktreeFiles) ||
            (candidate.parent == common && (name in worktreeFiles || name in sharedFiles))
    }
    connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
        override fun after(events: List<VFileEvent>) {
            var affected = false
            for (event in events) {
                if (event.fileSystem != fileSystem) continue
                val matches = when (event) {
                    is VFileMoveEvent -> relevant(event.oldPath) || relevant(event.newPath)
                    is VFilePropertyChangeEvent -> relevant(event.oldPath) || relevant(event.newPath)
                    else -> relevant(event.path)
                }
                if (!matches) continue
                affected = true
                // Newly created metadata directories were not in the VFS's cached child listings.
                if (event is VFileCreateEvent && event.isDirectory) {
                    val path = Path.of(event.path)
                    if (path.startsWith(worktrees) || path.startsWith(refs)) {
                        event.file?.let { VfsUtil.markDirtyAndRefresh(true, true, true, it) }
                    }
                }
            }
            if (affected) changed()
        }
    })
    try {
        // The flat parent watch catches creation of worktrees/ before the first linked checkout.
        // Explicit roots also cover common Git directories outside every open project's content roots.
        fileSystem.addRootToWatch(common.toString(), false)?.let(roots::add)
        roots.addAll(fileSystem.addRootsToWatch(listOf(worktrees.toString(), refs.toString()), true))
        val root = fileSystem.refreshAndFindFileByNioFile(common)
        if (root != null) {
            readAction { root.children } // Cache the parent listing, including a currently absent worktrees/.
            for (directory in listOf(worktrees, refs)) {
                val metadata = fileSystem.refreshAndFindFileByNioFile(directory) ?: continue
                readAction { VfsUtilCore.iterateChildrenRecursively(metadata, null) { true } }
            }
        }
        return AutoCloseable {
            connection.disconnect()
            fileSystem.removeWatchedRoots(roots)
        }
    } catch (error: Throwable) {
        connection.disconnect()
        fileSystem.removeWatchedRoots(roots)
        throw error
    }
}
