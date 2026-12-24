package de.nereide.strohhalm.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import de.nereide.strohhalm.data.SettingsRepository
import de.nereide.strohhalm.data.SyncInterval
import de.nereide.strohhalm.domain.ProbeReport
import de.nereide.strohhalm.domain.RepoRepository
import de.nereide.strohhalm.domain.SshKeyStore
import de.nereide.strohhalm.domain.StorageProbe
import de.nereide.strohhalm.domain.StrandedRepos
import de.nereide.strohhalm.ui.common.PickedFolder
import de.nereide.strohhalm.ui.common.appContainer
import de.nereide.strohhalm.work.ScheduleHealth
import de.nereide.strohhalm.work.ScheduleHealthSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom
import java.time.Instant

/**
 * Asked after a new backup folder is chosen while [count] repositories still
 * point at [oldFolder], which no longer exists.
 */
data class RelocationOffer(val newRoot: File, val oldFolder: String, val ids: Set<Long>) {
    val count: Int get() = ids.size
}

data class SettingsUiState(
    val storageRoot: String? = null,
    val notifyOnFailure: Boolean = true,
    val syncInterval: SyncInterval = SettingsRepository.DEFAULT_SYNC_INTERVAL,
)

/**
 * The interval is only stored here. [de.nereide.strohhalm.StrohhalmApp]
 * observes the preference and re-registers the periodic work on every change,
 * so there is exactly one place that talks to WorkManager.
 */
class SettingsViewModel(
    private val settings: SettingsRepository,
    private val keyStore: SshKeyStore,
    private val health: ScheduleHealthSource,
    private val repos: RepoRepository,
) : ViewModel() {

    /** Null until the first reading arrives; the screen shows nothing rather than a wrong verdict. */
    val scheduleHealth: StateFlow<ScheduleHealth?> = health.observe()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun refreshHealth() = health.refresh()

    val uiState: StateFlow<SettingsUiState> = combine(
        settings.storageRoot,
        settings.notifyOnFailure,
        settings.syncInterval,
    ) { root, notify, interval ->
        SettingsUiState(storageRoot = root, notifyOnFailure = notify, syncInterval = interval)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    private val _publicKey = MutableStateFlow<String?>(null)
    val publicKey: StateFlow<String?> = _publicKey.asStateFlow()

    private val _relocation = MutableStateFlow<RelocationOffer?>(null)
    val relocation: StateFlow<RelocationOffer?> = _relocation.asStateFlow()

    private val _probe = MutableStateFlow<ProbeReport?>(null)
    val probe: StateFlow<ProbeReport?> = _probe.asStateFlow()

    init {
        // Generating here means the key exists by the time the user looks for
        // it, rather than on the first sync attempt.
        viewModelScope.launch { _publicKey.value = keyStore.publicKeyLine() }
    }

    fun setStorageRoot(picked: PickedFolder?) {
        if (picked == null) return
        viewModelScope.launch {
            val report = withContext(Dispatchers.IO) {
                StorageProbe.write(
                    dir = picked.dir,
                    documentId = picked.documentId,
                    nonce = ByteArray(8)
                        .also { SecureRandom().nextBytes(it) }
                        .joinToString("") { b -> "%02x".format(b) },
                    writtenAt = Instant.now().toString(),
                )
            }
            report.onSuccess {
                settings.setStorageRoot(picked.dir)
                _probe.value = it
                offerRelocation(picked.dir)
            }
        }
    }

    /**
     * Only repositories whose old folder is gone are offered. One whose folder
     * still exists keeps its mirror where it is; moving real data is a separate
     * feature, and silently re-pointing the row would orphan it.
     */
    private suspend fun offerRelocation(newRoot: File) {
        val stranded = withContext(Dispatchers.IO) { StrandedRepos.of(repos.all(), newRoot) }
        if (stranded.isEmpty()) return
        _relocation.value = RelocationOffer(
            newRoot = newRoot,
            oldFolder = File(stranded.first().localPath).parent.orEmpty(),
            ids = stranded.map { it.id }.toSet(),
        )
    }

    fun confirmRelocation() {
        val offer = _relocation.value ?: return
        _relocation.value = null
        viewModelScope.launch { repos.relocate(offer.newRoot, offer.ids) }
    }

    fun dismissRelocation() {
        _relocation.value = null
    }

    fun setNotifyOnFailure(enabled: Boolean) {
        viewModelScope.launch { settings.setNotifyOnFailure(enabled) }
    }

    fun setSyncInterval(interval: SyncInterval) {
        viewModelScope.launch { settings.setSyncInterval(interval) }
    }

    fun regenerateKey() {
        viewModelScope.launch {
            keyStore.regenerate()
            _publicKey.value = keyStore.publicKeyLine()
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                SettingsViewModel(
                    settings = this.appContainer().settingsRepository,
                    keyStore = this.appContainer().sshKeyStore,
                    health = this.appContainer().scheduleHealth,
                    repos = this.appContainer().repoRepository,
                )
            }
        }
    }
}
