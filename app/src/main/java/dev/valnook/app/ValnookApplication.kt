package dev.valnook.app
import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import dev.valnook.app.cloud.CloudBackupWorkerOwner
import dev.valnook.data.cloud.CloudBackupCoordinator
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
@HiltAndroidApp
class ValnookApplication : Application(), CloudBackupWorkerOwner {
    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(base)
        dev.valnook.app.onboarding.OnboardingPreferences(base)
            .initialize(base.getDatabasePath("valnook.db").exists())
    }
    @Inject override lateinit var cloudBackupCoordinator: CloudBackupCoordinator
    @Inject lateinit var backupEncryption: dev.valnook.domain.encryption.BackupEncryptionService
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override fun onCreate() {
        super.onCreate()
        applicationScope.launch {
            cloudBackupCoordinator.initialize()
            // A key change that did not reach OneDrive before the process ended.
            runCatching { backupEncryption.resumePending() }
        }
    }
}
