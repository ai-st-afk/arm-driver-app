package ru.profstroyservices.armdriver.data.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import ru.profstroyservices.armdriver.BuildConfig
import ru.profstroyservices.armdriver.data.network.GatewayApi
import ru.profstroyservices.armdriver.data.network.InstallationReport
import ru.profstroyservices.armdriver.data.settings.DriverSettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DiagnosticUploader @Inject constructor(
    @ApplicationContext context: Context,
    private val journal: DiagnosticJournal,
    private val settings: DriverSettingsRepository,
    private val api: GatewayApi
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sending = Mutex()
    private val network = context.getSystemService(ConnectivityManager::class.java)

    fun start() {
        journal.start(scope)
        network.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var validated: Network? = null

            override fun onCapabilitiesChanged(net: Network, caps: NetworkCapabilities) {
                val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (online && validated != net) {
                    validated = net
                    journal.note("network.online")
                    requestUpload()
                } else if (!online && validated == net) {
                    validated = null
                    journal.note("network.offline")
                }
            }

            override fun onLost(net: Network) {
                if (validated == net) {
                    validated = null
                    journal.note("network.offline")
                }
            }
        })
        scope.launch {
            while (true) {
                delay(120_000)
                upload()
            }
        }
    }

    fun requestUpload() {
        scope.launch { upload() }
    }

    private suspend fun upload() {
        if (!sending.tryLock()) return
        try {
            val active = network.activeNetwork ?: return
            if (network.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) return
            val deviceId = settings.getOrCreateDeviceId()
            reportInstallation(deviceId)
            repeat(10) {
                val batch = journal.pending()
                if (batch.isEmpty()) return
                val accepted = api.uploadDiagnostics(DiagnosticBatch(deviceId, batch)).accepted_ids.toSet()
                val confirmed = batch.map { it.id }.filter { it in accepted }
                journal.acknowledge(confirmed)
                if (confirmed.size < batch.size) return
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Отказ доставки журнала не должен сам пополнять очередь журнала.
            Log.w("DiagnosticUploader", "Cannot deliver diagnostics", error)
        } finally {
            sending.unlock()
        }
    }

    private suspend fun reportInstallation(deviceId: String) {
        try {
            withTimeoutOrNull(5_000) {
                api.reportInstallation(
                    InstallationReport(
                        deviceId = deviceId,
                        driverId = settings.driverId.first(),
                        packageName = BuildConfig.APPLICATION_ID,
                        version = BuildConfig.VERSION_NAME,
                        versionCode = BuildConfig.VERSION_CODE,
                        manufacturer = Build.MANUFACTURER.orEmpty().filterNot(Char::isISOControl).take(32),
                        model = Build.MODEL.orEmpty().filterNot(Char::isISOControl).take(32),
                        androidApi = Build.VERSION.SDK_INT
                    )
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.d("DiagnosticUploader", "Installation report unavailable")
        }
    }
}
