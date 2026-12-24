package io.github.alexaprm.tal

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A module seen in a Bluetooth scan. */
data class FoundModule(
    val address: String,
    /** Null for a simulated module. */
    val device: BluetoothDevice?,
    val name: String,
    val advertised: Advertised?,
    val rssi: Int,
    val lastSeenMs: Long,
) {
    val role get() = advertised?.role ?: Role.UNASSIGNED
    val version get() = advertised?.version
    val chip get() = advertised?.chip ?: Chip.OTHER
}

/** Finds the modules: they all advertise the same service. */
@SuppressLint("MissingPermission")
class Scanner(context: Context) : ModuleSource {
    private val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val _modules = MutableStateFlow<Map<String, FoundModule>>(emptyMap())
    override val modules: StateFlow<Map<String, FoundModule>> = _modules
    private val _error = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = _error
    private var running = false

    override val bluetoothOn get() = adapter?.isEnabled == true

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: return
            val found = FoundModule(
                address = result.device.address,
                device = result.device,
                name = name,
                advertised = Advertised.parse(name),
                rssi = result.rssi,
                lastSeenMs = SystemClock.elapsedRealtime(),
            )
            _modules.value = _modules.value + (found.address to found)
        }

        override fun onScanFailed(errorCode: Int) {
            running = false
            _error.value = "Bluetooth scan failed (error $errorCode)"
        }
    }

    override fun start() {
        if (running) return
        val scanner = adapter?.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(listOf(filter), settings, callback)
            running = true
            _error.value = null
        } catch (e: Exception) {
            _error.value = "Bluetooth scan could not start: ${e.message}"
        }
    }

    override fun stop() {
        if (!running) return
        running = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Exception) {
        }
    }

    /** Forgets modules that have not advertised for a while. */
    override fun prune(maxAgeMs: Long, keep: Set<String>) {
        val now = SystemClock.elapsedRealtime()
        val kept = _modules.value.filter { now - it.value.lastSeenMs < maxAgeMs || it.key in keep }
        if (kept.size != _modules.value.size) _modules.value = kept
    }
}
