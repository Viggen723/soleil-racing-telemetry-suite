package com.example.soleilracingproject.features.analysis.data

import androidx.room3.withWriteTransaction
import com.example.soleilracingproject.data.local.AppDatabase
import com.example.soleilracingproject.features.analysis.data.backup.SessionBackupFormat
import com.example.soleilracingproject.data.mapper.toDomain
import com.example.soleilracingproject.data.mapper.toEntity
import com.example.soleilracingproject.model.analysis.Lap
import com.example.soleilracingproject.model.analysis.Session
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class AnalysisRepository internal constructor(
    private val database: AppDatabase,
    private val accountChanges: Flow<String?>?,
    private val backupOwnerUid: () -> String?,
) {
    constructor(database: AppDatabase, backupOwnerUid: () -> String? = { null }) :
        this(database, null, backupOwnerUid)

    private val sessionDao = database.sessionDao()
    private val lapDao = database.lapDao()
    private val telemetryDao = database.telemetryDao()

    fun getAllSessions(): Flow<List<Session>> {
        return accountScoped(emptyList(), sessionDao::getAllSessionsWithLaps).map { sessionsWithLaps ->
            sessionsWithLaps.map { (sessionEntity, lapWithTelemetryList) ->
                val laps = lapWithTelemetryList.sortedBy { it.lap.lapNumber }.map { it.toDomain() }
                sessionEntity.toDomain(laps)
            }
        }
    }

    fun getLapWithTelemetry(lapId: String): Flow<Lap?> {
        return accountScoped(null) { prefix -> lapDao.getLapWithTelemetry(lapId, prefix) }.map { lapWithTelemetry ->
            lapWithTelemetry?.toDomain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> accountScoped(empty: T, query: (String?) -> Flow<T>): Flow<T> {
        val changes = accountChanges ?: return query(null)
        return changes.flatMapLatest { uid ->
            if (uid == null) flowOf(empty)
            else query(SessionBackupFormat.prefix(uid)).map { if (captureBackupOwner() == uid) it else empty }
        }
    }

    suspend fun deleteSession(session: Session) = editOwnedSession(session.id) {
        sessionDao.deleteSessionById(session.id)
    }

    suspend fun updateSession(session: Session) = editOwnedSession(session.id) {
        sessionDao.updateSessionDetails(session.id, session.title, session.vehicleId)
    }

    private suspend fun editOwnedSession(id: String, edit: suspend () -> Unit) {
        val uid = captureBackupOwner()
        database.withWriteTransaction {
            if (accountChanges != null) {
                val path = sessionDao.getSessionEntity(id)?.remoteStorageUrl
                if (uid == null || uid != captureBackupOwner() ||
                    path?.startsWith(SessionBackupFormat.prefix(uid)) != true
                ) return@withWriteTransaction
            }
            edit()
        }
    }

    internal fun observePendingBackupIds(prefix: String) = sessionDao.observePendingBackupIds(prefix)

    internal suspend fun claimBackup(id: String, path: String) = sessionDao.claimBackup(id, path)

    internal suspend fun readPendingBackup(id: String, path: String): Session? {
        val stored = sessionDao.readSessionWithLaps(id)
        return stored?.takeIf { !it.session.isSynced && it.session.remoteStorageUrl == path }?.let { (session, laps) ->
            session.toDomain(laps.sortedBy { it.lap.lapNumber }.map { it.toDomain() })
        }
    }

    internal suspend fun confirmBackup(id: String, path: String) = sessionDao.confirmBackup(id, path)

    internal fun captureBackupOwner() = backupOwnerUid()

    internal suspend fun hasSession(id: String) = sessionDao.hasSession(id)

    internal suspend fun restoreSession(session: Session, uid: String, checkAccount: () -> Unit) {
        database.withWriteTransaction {
            checkAccount()
            if (hasSession(session.id)) return@withWriteTransaction
            sessionDao.insertSession(session.toEntity().copy(
                remoteStorageUrl = SessionBackupFormat.path(uid, session.id),
                isSynced = true,
            ))
            insertLapsAndTelemetry(session)
            checkAccount()
        }
    }

    suspend fun addSession(session: Session, ownerUid: String? = captureBackupOwner()) = database.withWriteTransaction {
        val previous = sessionDao.getSessionEntity(session.id)
        val path = ownerUid?.let { runCatching { SessionBackupFormat.path(it, session.id) }.getOrNull() }
        if (previous?.remoteStorageUrl != null && previous.remoteStorageUrl != path) return@withWriteTransaction
        sessionDao.insertSession(session.toEntity().copy(
            remoteStorageUrl = previous?.remoteStorageUrl ?: path,
            isSynced = previous?.isSynced ?: false,
        ))

        insertLapsAndTelemetry(session)
    }

    private suspend fun insertLapsAndTelemetry(session: Session) {
        session.laps.forEach { lap ->
            lapDao.insertNewLap(lap.toEntity())

            val telemetryEntities = lap.telemetryPoints.map { point ->
                point.toEntity(sessionId = session.id, lapId = lap.id)
            }
            telemetryEntities.chunked(1000).forEach { batch ->
                telemetryDao.insertTelemetryBatch(batch)
            }
        }
    }
}
