package com.example.soleilracingproject.features.analysis.data.backup

import com.example.soleilracingproject.features.analysis.data.AnalysisRepository
import com.example.soleilracingproject.model.analysis.Session
import dev.gitlive.firebase.Firebase
import dev.gitlive.firebase.auth.auth
import dev.gitlive.firebase.database.database
import dev.gitlive.firebase.options
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.serializer
import kotlin.time.Clock

enum class SessionBackupStatus { PENDING, UPLOADING, CONFIRMED, FAILED }

internal interface BackupAccount {
    fun currentUid(): String?
    val uidChanges: Flow<String?>
}

internal class FirebaseBackupAccount : BackupAccount {
    override fun currentUid(): String? = Firebase.auth.currentUser?.uid
    override val uidChanges = flow { emitAll(Firebase.auth.authStateChanged.map { it?.uid }) }
}

internal fun interface BackupSnapshot {
    suspend fun read(relativePath: String): String?
}

internal interface BackupTransport {
    suspend fun awaitConnection(): Boolean
    suspend fun readSessions(prefix: String): Map<String, BackupSnapshot>
    suspend fun read(path: String): String?
    // Returns only after a server acknowledgement.
    suspend fun write(path: String, value: String)
}

internal class FirebaseBackupTransport : BackupTransport {
    private fun database() = Firebase.database(
        Firebase.options.databaseUrl?.takeIf { it.isNotBlank() }
            ?: error("Firebase Realtime Database URL is missing from the app configuration")
    )

    override suspend fun awaitConnection(): Boolean = withTimeoutOrNull(5_000) {
        database().reference(".info/connected").valueEvents.first {
            val connected = it.value
            connected == true || connected?.toString() == "1"
        }
        true
    } ?: false

    override suspend fun readSessions(prefix: String): Map<String, BackupSnapshot> {
        val manifestPrefix = prefix.replace("/sessions/", "/manifests/")
        val manifestsSnapshot = try {
            database().reference(manifestPrefix.removeSuffix("/")).get()
        } catch (_: Exception) { null }

        if (manifestsSnapshot != null && manifestsSnapshot.exists && manifestsSnapshot.children.iterator().hasNext()) {
            return manifestsSnapshot.children.mapNotNull { child ->
                val key = child.key ?: return@mapNotNull null
                val manifestJson = when (val v = child.value) {
                    is String -> v
                    null -> null
                    else -> v.toString()
                } ?: return@mapNotNull null
                key to BackupSnapshot { path ->
                    if (path == "complete") {
                        manifestJson
                    } else {
                        read("$prefix$key/$path")
                    }
                }
            }.toMap()
        }

        // Fallback for older backups stored directly under sessions
        return database().reference(prefix.removeSuffix("/")).get().children.mapNotNull { session ->
            val key = session.key ?: return@mapNotNull null
            key to BackupSnapshot { path ->
                val node = session.child(path)
                if (node.exists) {
                    when (val v = node.value) {
                        is String -> v
                        null -> null
                        else -> v.toString()
                    }
                } else null
            }
        }.toMap()
    }

    override suspend fun read(path: String): String? =
        database().reference(path).get().let { snapshot ->
            if (snapshot.exists) {
                when (val v = snapshot.value) {
                    is String -> v
                    null -> null
                    else -> v.toString()
                }
            } else null
        }

    // GitLive's inline overload targets JVM 17; keep Soleil's Android target at JVM 11.
    @Suppress("DEPRECATION")
    override suspend fun write(path: String, value: String) {
        println("FirebaseBackupTransport: Writing to $path (size: ${value.length})")
        database().reference(path).setValue(String.serializer(), value, encodeDefaults = false)
        println("FirebaseBackupTransport: Successfully wrote to $path")
    }
}

class SessionBackupRepository internal constructor(
    private val local: AnalysisRepository,
    private val account: BackupAccount,
    private val remote: BackupTransport,
    retryIntervalMs: Long = 30_000,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _statuses = MutableStateFlow<Map<String, SessionBackupStatus>>(emptyMap())
    val statuses = _statuses.asStateFlow()

    init {
        scope.launch {
            account.uidChanges.retryWhen { _, _ -> delay(retryIntervalMs); true }
                .distinctUntilChanged().collectLatest { uid ->
                    _statuses.value = emptyMap()
                    if (uid != null) {
                        coroutineScope {
                            launch { restoreWhenConnected(uid, retryIntervalMs) }
                            val pending = local.observePendingBackupIds(SessionBackupFormat.prefix(uid)).distinctUntilChanged()
                            val retryTicks = flow {
                                while (true) {
                                    emit(Unit)
                                    delay(retryIntervalMs)
                                }
                            }
                            combine(pending, retryTicks) { ids, _ -> ids }.conflate().collect { ids ->
                                backUpPending(uid, ids)
                            }
                        }
                    }
                }
        }
    }

    private suspend fun restoreWhenConnected(uid: String, retryIntervalMs: Long) {
        while (true) {
            try {
                checkAccount(uid)
                if (remote.awaitConnection()) {
                    println("SessionBackupRepository: Account $uid connected, starting restoreSessions...")
                    restoreSessions(uid)
                    println("SessionBackupRepository: Finished restoreSessions for $uid")
                    return
                }
            } catch (_: TimeoutCancellationException) {
                // Retry a timed-out download when the account is still active.
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                println("SessionBackupRepository: Restore when connected error: ${e.message}")
                e.printStackTrace()
            }
            delay(retryIntervalMs)
        }
    }

    private suspend fun restoreSessions(uid: String) {
        val prefix = SessionBackupFormat.prefix(uid)
        val sessions = withTimeout(60_000) {
            checkAccount(uid)
            remote.readSessions(prefix)
        }
        println("SessionBackupRepository: Found ${sessions.size} backup sessions in Firebase for $uid")
        checkAccount(uid)
        for ((key, snapshot) in sessions) {
            checkAccount(uid)
            try {
                val marker = snapshot.read("complete") ?: run {
                    println("SessionBackupRepository: Backup $key has no 'complete' marker yet")
                    continue
                }
                val manifest = decodeManifest(marker)
                check(SessionBackupFormat.path(uid, manifest.sessionId) == prefix + key)
                if (local.hasSession(manifest.sessionId)) {
                    println("SessionBackupRepository: Local DB already has session ${manifest.sessionId}, skipping restore")
                    continue
                }
                println("SessionBackupRepository: Reconstructing session ${manifest.sessionId}...")
                val session = reconstruct(manifest, snapshot::read)
                local.restoreSession(session, uid) { checkAccount(uid) }
                println("SessionBackupRepository: Successfully restored session ${manifest.sessionId} to local DB!")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                println("SessionBackupRepository: Error restoring session $key: ${e.message}")
                e.printStackTrace()
            }
        }
    }

    private suspend fun backUpPending(uid: String, ids: List<String>) {
        val pending = ids.toSet()
        _statuses.update { statuses ->
            statuses.filter { (id, status) -> id in pending || status == SessionBackupStatus.CONFIRMED }
        }
        if (ids.isEmpty()) return
        // Bind unowned local rows even when the logger's Wi-Fi has no Internet.
        val paths = ids.mapNotNull { id ->
            try {
                checkAccount(uid)
                val path = SessionBackupFormat.path(uid, id)
                local.claimBackup(id, path)
                _statuses.update { if (id in it) it else it + (id to SessionBackupStatus.PENDING) }
                id to path
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                setStatus(id, SessionBackupStatus.FAILED)
                null
            }
        }
        if (paths.isEmpty()) return
        val connected = try {
            remote.awaitConnection()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            paths.forEach { (id, _) -> setStatus(id, SessionBackupStatus.FAILED) }
            return
        }
        if (!connected) return

        for ((id, path) in paths) {
            try {
                checkAccount(uid)
                val session = local.readPendingBackup(id, path) ?: continue
                setStatus(id, SessionBackupStatus.UPLOADING)
                upload(uid, path, session)
                local.confirmBackup(id, path)
                setStatus(id, SessionBackupStatus.CONFIRMED)
            } catch (e: TimeoutCancellationException) {
                println("SessionBackupRepository: Timeout uploading $id: ${e.message}")
                setStatus(id, SessionBackupStatus.FAILED)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                println("SessionBackupRepository: Failed uploading $id")
                e.printStackTrace()
                setStatus(id, SessionBackupStatus.FAILED)
            }
        }
    }

    private suspend fun upload(uid: String, path: String, session: Session) {
        val completePath = "$path/complete"
        val key = session.id.encodeToByteArray().toHexString()
        val manifestPath = "users/$uid/manifests/$key"

        read(uid, completePath)?.let { existing ->
            readManifest(existing, session.id)
            // Firebase get() can return cached or locally queued data. Re-acknowledge the
            // identical immutable marker before changing the durable local sync state.
            write(uid, completePath, existing)
            write(uid, manifestPath, existing)
            return
        }

        session.laps.forEachIndexed { lapIndex, lap ->
            lap.telemetryPoints.asSequence().chunked(SessionBackupFormat.CHUNK_SIZE).forEachIndexed { index, points ->
                write(uid, "$path/chunks/$lapIndex/$index", SessionBackupFormat.encodeChunk(points))
            }
        }
        val manifest = BackupManifest(
            SessionBackupFormat.VERSION, session.id, session.title, session.vehicleId, session.track,
            session.dateEpoch, Clock.System.now().toEpochMilliseconds(), session.laps.map(::BackupLap),
        )
        val manifestJson = Json.encodeToString(manifest)
        write(uid, completePath, manifestJson)
        write(uid, manifestPath, manifestJson)
    }

    /** Reads a complete backup for the current account. The caller decides whether to import it. */
    suspend fun readBackedUpSession(sessionId: String): Session? {
        val uid = account.currentUid() ?: return null
        val path = SessionBackupFormat.path(uid, sessionId)
        val completePath = "$path/complete"
        val marker = read(uid, completePath) ?: return null
        val manifest = readManifest(marker, sessionId)
        val session = reconstruct(manifest) { relativePath -> read(uid, "$path/$relativePath") }
        // Verify the cached marker with a server acknowledgement for explicit read-back.
        write(uid, completePath, marker)
        checkAccount(uid)
        return session
    }

    suspend fun deleteBackedUpSession(sessionId: String) {
        val uid = account.currentUid() ?: return
        val key = sessionId.encodeToByteArray().toHexString()
        val path = SessionBackupFormat.path(uid, sessionId)
        val manifestPath = "users/$uid/manifests/$key"
        try {
            remote.write(path, "")
            remote.write(manifestPath, "")
            println("SessionBackupRepository: Deleted cloud backup for $sessionId")
        } catch (e: Exception) {
            println("SessionBackupRepository: Failed deleting cloud backup for $sessionId: ${e.message}")
        }
    }

    private suspend fun reconstruct(manifest: BackupManifest, readNode: suspend (String) -> String?): Session {
        val laps = manifest.laps.mapIndexed { lapIndex, lap ->
            val points = buildList {
                var remaining = lap.sampleCount
                var chunkIndex = 0
                while (remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    val data = readNode("chunks/$lapIndex/$chunkIndex") ?: break
                    val chunk = SessionBackupFormat.decodeChunk(data)
                    if (chunk.isEmpty()) break
                    addAll(chunk)
                    remaining -= chunk.size
                    chunkIndex++
                }
            }
            lap.toLap(manifest.sessionId, points)
        }
        return manifest.toSession(laps)
    }

    private fun readManifest(value: String, sessionId: String): BackupManifest =
        decodeManifest(value).also {
            check(it.sessionId == sessionId) { "Mismatched session backup" }
        }

    private fun decodeManifest(value: String): BackupManifest {
        check(value.length <= SessionBackupFormat.MAX_NODE_BYTES) { "Backup manifest too large" }
        return Json.decodeFromString<BackupManifest>(value).also {
            check(it.version == SessionBackupFormat.VERSION) { "Unsupported session backup" }
        }
    }

    private fun checkAccount(uid: String) {
        if (account.currentUid() != uid) throw CancellationException("Backup account changed")
    }

    private suspend fun read(uid: String, path: String): String? = withTimeout(15_000) {
        checkAccount(uid)
        remote.read(path)
    }

    private suspend fun write(uid: String, path: String, value: String) = withTimeout(15_000) {
        checkAccount(uid)
        check(value.encodeToByteArray().size <= SessionBackupFormat.MAX_NODE_BYTES) { "Backup node too large" }
        remote.write(path, value)
    }

    private fun setStatus(id: String, status: SessionBackupStatus) {
        _statuses.update { it + (id to status) }
    }

    internal fun close(): Job {
        scope.cancel()
        return scope.coroutineContext.job
    }
}
