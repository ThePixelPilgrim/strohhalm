package de.nereide.strohhalm

import android.content.Context
import android.os.storage.StorageManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import de.nereide.strohhalm.data.SettingsRepository
import de.nereide.strohhalm.data.StrohhalmDatabase
import de.nereide.strohhalm.data.SyncEventDao
import de.nereide.strohhalm.domain.DefaultSyncLog
import de.nereide.strohhalm.domain.DefaultRepoRepository
import de.nereide.strohhalm.domain.EncryptedSshKeyStore
import de.nereide.strohhalm.domain.GitMirror
import de.nereide.strohhalm.domain.MirrorAccess
import de.nereide.strohhalm.domain.MirrorCompaction
import de.nereide.strohhalm.domain.git.ProtocolMirror
import de.nereide.strohhalm.domain.RepoRepository
import de.nereide.strohhalm.domain.SshKeyStore
import de.nereide.strohhalm.domain.SyncLog
import de.nereide.strohhalm.domain.SyncRunner
import de.nereide.strohhalm.domain.archive.ArchiveNames
import de.nereide.strohhalm.domain.archive.ArchiveStore
import de.nereide.strohhalm.domain.archive.CacheSpace
import de.nereide.strohhalm.work.AndroidScheduleHealthSource
import de.nereide.strohhalm.work.ScheduleHealthSource
import de.nereide.strohhalm.work.SyncForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Service-locator container exposing the app's singletons. No Hilt. */
interface AppContainer {
    val settingsRepository: SettingsRepository
    val repoRepository: RepoRepository
    val sshKeyStore: SshKeyStore
    val gitMirror: GitMirror
    val syncRunner: SyncRunner

    /** History of sync attempts; the Activity screen reads it. */
    val syncLog: SyncLog
    val syncEventDao: SyncEventDao

    /** Whether the periodic sync can actually run; Settings shows it. */
    val scheduleHealth: ScheduleHealthSource
    val archiveStore: ArchiveStore
    val archiveMaintenance: ArchiveMaintenance

    /**
     * Shared by [syncRunner] and the detail screen's packer. There is exactly
     * one, because it only excludes anything if both sides hold the same lock.
     */
    val mirrorCompaction: MirrorCompaction
    val mirrorAccess: MirrorAccess

    /**
     * Scope living as long as the process — used for fire-and-forget work that
     * must not die with a ViewModel or screen.
     */
    val applicationScope: CoroutineScope

    /**
     * The cache allowance an archive is built against. Asking what could be
     * freed is only half of it; see [CacheSpace] and `reserveOrRefuse`.
     */
    val cacheSpace: CacheSpace
}

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "settings"
)

class DefaultAppContainer(context: Context) : AppContainer {

    private val appContext = context.applicationContext

    override val applicationScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(appContext.settingsDataStore)
    }

    override val sshKeyStore: SshKeyStore by lazy {
        EncryptedSshKeyStore(appContext.filesDir)
    }

    override val gitMirror: GitMirror by lazy {
        ProtocolMirror(keyPairProvider = { sshKeyStore.keyPair() })
    }

    override val repoRepository: RepoRepository by lazy {
        DefaultRepoRepository(
            dao = StrohhalmDatabase.getInstance(appContext).repoDao(),
            storageRoot = { settingsRepository.requireStorageRoot() },
            clock = System::currentTimeMillis
        )
    }

    override val mirrorAccess: MirrorAccess = MirrorAccess()

    override val syncEventDao: SyncEventDao by lazy {
        StrohhalmDatabase.getInstance(appContext).syncEventDao()
    }

    override val syncLog: SyncLog by lazy { DefaultSyncLog(syncEventDao) }

    override val scheduleHealth: ScheduleHealthSource by lazy {
        AndroidScheduleHealthSource(appContext, settingsRepository)
    }

    override val syncRunner: SyncRunner by lazy {
        SyncRunner(
            repos = repoRepository,
            mirror = gitMirror,
            scope = applicationScope,
            foreground = SyncForegroundService.hold(appContext),
            access = mirrorAccess,
            log = syncLog,
        )
    }

    override val mirrorCompaction: MirrorCompaction by lazy {
        MirrorCompaction(
            repos = repoRepository,
            access = mirrorAccess,
            scope = applicationScope,
            sizeOf = { gitMirror.sizeBytes(it) },
        )
    }

    override val archiveStore: ArchiveStore by lazy {
        ArchiveStore(File(appContext.cacheDir, "archives"))
    }

    override val archiveMaintenance: ArchiveMaintenance by lazy {
        ArchiveMaintenance(
            store = archiveStore,
            mirrors = {
                repoRepository.all().map {
                    ArchiveNames.slugForMirror(File(it.localPath)) to File(it.localPath)
                }
            },
            scope = applicationScope,
        )
    }

    /**
     * Both `StorageManager` APIs used here are API 26, which is minSdk. Each
     * has a fallback, because a precheck that crashes is worse than one that
     * approximates.
     *
     * `appContext`, never the raw `context`: `DefaultAppContainer` is a
     * process-lifetime singleton, and capturing an Activity would leak it.
     */
    override val cacheSpace: CacheSpace = object : CacheSpace {

        /**
         * What the system could free for us, not merely what is unused right
         * now. The difference is other apps' reclaimable caches; asking for the
         * smaller figure would refuse builds the device could comfortably do.
         */
        override suspend fun allocatable(): Long = withContext(Dispatchers.IO) {
            runCatching {
                val storage = appContext.getSystemService(StorageManager::class.java)
                storage.getAllocatableBytes(storage.getUuidForPath(appContext.cacheDir))
            }.getOrElse { appContext.cacheDir.usableSpace }
        }

        /**
         * `allocateBytes` is what turns the reported figure into real free
         * space, by clearing other apps' caches. It throws `IOException` when
         * it cannot — that is a refusal, not a fault, so it maps to false.
         *
         * Any other throwable means the device would not answer at all; there
         * we fall back to what is plainly free, which cannot over-promise.
         */
        override suspend fun reserve(bytes: Long): Boolean = withContext(Dispatchers.IO) {
            try {
                val storage = appContext.getSystemService(StorageManager::class.java)
                storage.allocateBytes(storage.getUuidForPath(appContext.cacheDir), bytes)
                true
            } catch (e: IOException) {
                false
            } catch (e: Throwable) {
                appContext.cacheDir.usableSpace >= bytes
            }
        }
    }
}
