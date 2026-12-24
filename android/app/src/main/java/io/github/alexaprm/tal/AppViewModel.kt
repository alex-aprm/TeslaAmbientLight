package io.github.alexaprm.tal

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class TaskState { WAITING, RUNNING, DONE, SKIPPED, FAILED }

/** Progress of a long operation (update, setup) on one module. */
data class ModuleTask(val state: TaskState, val text: String, val progress: Float? = null)

data class LightsUi(
    val loading: Boolean = false,
    val config: CarConfig? = null,
    val error: String? = null,
)

data class DiagUi(
    val address: String? = null,
    val info: ModuleInfo? = null,
    val state: LightState? = null,
    val error: String? = null,
)

data class FirmwareUi(
    val set: FirmwareSet? = null,
    val checking: Boolean = false,
    val note: String? = null,
)

/** Set before the view model is created: `adb shell am start -n io.github.alexaprm.tal/.MainActivity --ez demo true`. */
object Demo {
    var enabled = false
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val context: Context get() = getApplication()
    private val prefs = app.getSharedPreferences("tal", Context.MODE_PRIVATE)
    private val demo = if (Demo.enabled) DemoSource() else null
    private val scanner: ModuleSource = demo ?: Scanner(app)
    private val repository = FirmwareRepository(app)

    val modules: StateFlow<Map<String, FoundModule>> = scanner.modules
    val scanError: StateFlow<String?> = scanner.error

    private val _password = MutableStateFlow(prefs.getString("password", Protocol.DEFAULT_PASSWORD) ?: Protocol.DEFAULT_PASSWORD)
    val password: StateFlow<String> = _password

    // A password change that reached only some of the modules leaves two
    // passwords in use; the other one is tried when the first is refused.
    private var alternatePassword: String? = prefs.getString("password_alt", null)

    /** Shown once as a snackbar. */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    /** A module refused the saved password: ask the user for the right one. */
    private val _passwordPrompt = MutableStateFlow(false)
    val passwordPrompt: StateFlow<Boolean> = _passwordPrompt

    /** Name of the operation that keeps the app busy, null when idle. */
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy

    private val _tasks = MutableStateFlow<Map<String, ModuleTask>>(emptyMap())
    val tasks: StateFlow<Map<String, ModuleTask>> = _tasks

    private val _firmware = MutableStateFlow(FirmwareUi())
    val firmware: StateFlow<FirmwareUi> = _firmware

    private val _lights = MutableStateFlow(LightsUi())
    val lights: StateFlow<LightsUi> = _lights

    private val _diag = MutableStateFlow(DiagUi())
    val diag: StateFlow<DiagUi> = _diag

    // One Bluetooth connection at a time, shared by everything.
    private val bleLock = Mutex()
    private var connection: ModuleLink? = null
    private var connectionAddress: String? = null
    private var keepVisible: Set<String> = emptySet()

    private val configSignal = Channel<Unit>(Channel.CONFLATED)
    private val testSignal = Channel<Unit>(Channel.CONFLATED)

    /** The situation being emulated on the car, null when test mode is off. */
    private val _test = MutableStateFlow<TestState?>(null)
    val test: StateFlow<TestState?> = _test
    private var persistPending = false
    private var diagJob: Job? = null

    init {
        if (demo != null) {
            _firmware.value = FirmwareUi(set = demo.firmware)
        } else {
            _firmware.value = FirmwareUi(set = repository.bundled())
            checkForRelease()
        }
        viewModelScope.launch {
            while (true) {
                delay(3_000)
                scanner.prune(20_000, keepVisible + setOfNotNull(connectionAddress))
            }
        }
        viewModelScope.launch {
            // Conflated: a dragged slider sends only the latest state.
            for (signal in testSignal) {
                val master = master() ?: continue
                val state = _test.value
                try {
                    withModule(master.address) { it.request(Protocol.OP_TEST, state?.encode() ?: ByteArray(0)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _test.value = null
                    report(e)
                }
            }
        }
        viewModelScope.launch {
            for (signal in configSignal) {
                val config = _lights.value.config ?: continue
                val master = master() ?: continue
                val persist = persistPending
                persistPending = false
                try {
                    withModule(master.address) {
                        it.request(Protocol.OP_SET_CONFIG, byteArrayOf(if (persist) 1 else 0) + config.encode())
                    }
                    _lights.update { it.copy(error = null) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (persist) persistPending = true
                    _lights.update { it.copy(error = e.message) }
                    report(e)
                }
            }
        }
    }

    // ---- Scanning -----------------------------------------------------------

    val bluetoothOn get() = scanner.bluetoothOn
    fun startScan() = scanner.start()
    fun stopScan() = scanner.stop()

    fun sortedModules(found: Map<String, FoundModule>): List<FoundModule> {
        val order = listOf(Role.MASTER, Role.FRONT_LEFT, Role.FRONT_RIGHT, Role.REAR_LEFT, Role.REAR_RIGHT, Role.UNASSIGNED)
        return found.values.sortedWith(compareBy({ order.indexOf(it.role) }, { it.address }))
    }

    private fun master() = modules.value.values.firstOrNull { it.role == Role.MASTER }

    // ---- Connection ---------------------------------------------------------

    private suspend fun <T> withModule(address: String, block: suspend (ModuleLink) -> T): T = bleLock.withLock {
        var c = connection
        if (c == null || connectionAddress != address || !c.isConnected) {
            closeConnection()
            val found = modules.value[address] ?: throw ModuleException("The module is not in range any more")
            c = demo?.link(address) ?: TalConnection(context, found.device ?: throw ModuleException("Not a Bluetooth module"))
            connection = c
            connectionAddress = address
            try {
                c.connect()
                val alternate = alternatePassword
                if (!c.authenticate(_password.value) && (alternate == null || !c.authenticate(alternate))) {
                    _passwordPrompt.value = true
                    throw ModuleException("Wrong module password", Protocol.ST_UNAUTHORIZED)
                }
            } catch (e: Exception) {
                closeConnection()
                throw e
            }
        }
        try {
            block(c)
        } catch (e: Exception) {
            if (!c.isConnected) closeConnection()
            throw e
        }
    }

    private fun closeConnection() {
        connection?.close()
        connection = null
        connectionAddress = null
    }

    /** Drops the connection, e.g. when the app goes to the background. */
    fun disconnect() {
        _test.value = null  // the master leaves test mode when the connection drops
        viewModelScope.launch { bleLock.withLock { closeConnection() } }
    }

    private fun report(e: Exception) {
        if (e is ModuleException && e.status == Protocol.ST_UNAUTHORIZED) return  // the password dialog says it
        _message.value = e.message ?: "Something went wrong"
    }

    fun messageShown() {
        _message.value = null
    }

    fun setPassword(value: String) {
        rememberPassword(value, null)
        _passwordPrompt.value = false
        disconnect()
    }

    private fun rememberPassword(value: String, alternate: String?) {
        _password.value = value
        alternatePassword = alternate
        prefs.edit().putString("password", value).putString("password_alt", alternate).apply()
    }

    fun dismissPasswordPrompt() {
        _passwordPrompt.value = false
    }

    /** Runs a short one-module action with the busy indicator and error reporting. */
    private fun action(name: String, address: String, done: String? = null, block: suspend (ModuleLink) -> Unit) {
        if (_busy.value != null) return
        _busy.value = name
        viewModelScope.launch {
            try {
                withModule(address, block)
                if (done != null) _message.value = done
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            } finally {
                _busy.value = null
            }
        }
    }

    // ---- Module actions -----------------------------------------------------

    fun identify(address: String) = action("Blinking", address) {
        it.request(Protocol.OP_IDENTIFY, byteArrayOf(6))
    }

    fun setRole(address: String, role: Role) = action("Assigning role", address, "Role set to ${role.title}. The module is restarting.") {
        it.request(Protocol.OP_SET_ROLE, byteArrayOf(role.id.toByte()))
        it.request(Protocol.OP_REBOOT)
        closeConnection()
    }

    fun setBoard(address: String, board: Int) = action("Changing board type", address, "Board type changed. The master is restarting.") {
        it.request(Protocol.OP_SET_BOARD, byteArrayOf(board.toByte()))
        it.request(Protocol.OP_REBOOT)
        closeConnection()
    }

    fun reboot(address: String) = action("Restarting", address, "The module is restarting.") {
        it.request(Protocol.OP_REBOOT)
        closeConnection()
    }

    fun factoryReset(address: String) = action("Resetting", address, "Settings erased. The module is restarting without a role.") {
        it.request(Protocol.OP_FACTORY_RESET)
        closeConnection()
    }

    // ---- Lights (master) ----------------------------------------------------

    fun loadLights() {
        if (_lights.value.loading) return
        val master = master()
        if (master == null) {
            _lights.value = LightsUi(error = "The master module is not in range. Switch the car on and stay close to it.")
            return
        }
        _lights.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val config = withModule(master.address) { CarConfig.parse(it.request(Protocol.OP_GET_CONFIG)) }
                _lights.value = LightsUi(config = config)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _lights.value = LightsUi(error = e.message)
            }
        }
    }

    /**
     * Shows the change on the car right away. [persist] false is for values
     * that are still being dragged: they are not written to flash.
     */
    fun setConfig(config: CarConfig, persist: Boolean) {
        _lights.update { it.copy(config = config) }
        if (persist) persistPending = true
        configSignal.trySend(Unit)
    }

    fun replayWelcome() = masterRequest(Protocol.OP_REPLAY_WELCOME)

    /** Test mode: null switches it off and the car's own state takes over. */
    fun setTest(state: TestState?) {
        if (state == null && _test.value == null) return
        _test.value = state
        testSignal.trySend(Unit)
    }

    /** Every strip of the car blinks white together for a few seconds. */
    fun blinkAll() = masterRequest(Protocol.OP_BLINK_ALL, byteArrayOf(6))

    private fun masterRequest(op: Int, payload: ByteArray = ByteArray(0)) {
        val master = master() ?: return
        viewModelScope.launch {
            try {
                withModule(master.address) { it.request(op, payload) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            }
        }
    }

    // ---- Diagnostics --------------------------------------------------------

    fun startDiagnostics(address: String) {
        diagJob?.cancel()
        _diag.value = DiagUi(address = address)
        diagJob = viewModelScope.launch {
            while (true) {
                try {
                    val (info, state) = withModule(address) {
                        it.readInfo() to LightState.parse(it.request(Protocol.OP_STATE))
                    }
                    _diag.value = DiagUi(address, info, state)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _diag.update { it.copy(error = e.message) }
                    if (e is ModuleException && e.status == Protocol.ST_UNAUTHORIZED) return@launch
                    delay(2_000)
                }
                delay(1_000)
            }
        }
    }

    fun stopDiagnostics() {
        diagJob?.cancel()
        diagJob = null
    }

    // ---- Firmware -----------------------------------------------------------

    fun checkForRelease() {
        if (_firmware.value.checking || demo != null) return
        _firmware.update { it.copy(checking = true, note = null) }
        viewModelScope.launch {
            try {
                val release = repository.latestRelease()
                val current = _firmware.value.set?.version
                val newer = current == null || (release.version != null && release.version > current)
                _firmware.update { if (newer) FirmwareUi(set = release) else it.copy(checking = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _firmware.update { it.copy(checking = false, note = "Could not check GitHub for a newer release: ${e.message}") }
            }
        }
    }

    fun useFirmwareFile(uri: Uri) {
        viewModelScope.launch {
            try {
                _firmware.value = FirmwareUi(set = repository.fromFile(uri))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            }
        }
    }

    fun needsUpdate(module: FoundModule): Boolean {
        val available = _firmware.value.set ?: return false
        if (module.chip !in available.chips) return false  // no image for this board
        val version = available.version ?: return true  // a picked file: offer it to every module of its chip
        val installed = module.version ?: return true
        return installed < version
    }

    /** Updates the given modules one after another, the master last. */
    fun update(addresses: List<String>) {
        val set = _firmware.value.set ?: return
        if (_busy.value != null) return
        // The master carries the Wi-Fi network: do it last, so the doors are not left alone mid-way.
        val targets = addresses.mapNotNull { modules.value[it] }.sortedBy { if (it.role == Role.MASTER) 1 else 0 }
        if (targets.isEmpty()) return
        _busy.value = "Updating firmware"
        keepVisible = targets.map { it.address }.toSet()
        _tasks.value = targets.associate { it.address to ModuleTask(TaskState.WAITING, "Waiting") }
        viewModelScope.launch {
            try {
                for (target in targets) {
                    try {
                        updateOne(target, set)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        task(target.address, TaskState.FAILED, e.message ?: "Failed")
                        bleLock.withLock { closeConnection() }
                    }
                }
            } finally {
                keepVisible = emptySet()
                scanner.start()
                _busy.value = null
            }
        }
    }

    private suspend fun updateOne(target: FoundModule, set: FirmwareSet) {
        val address = target.address
        task(address, TaskState.RUNNING, "Connecting")
        val info = withModule(address) { it.readInfo() }
        val image = set.imageFor(info.chip)
        if (image == null) {
            task(address, TaskState.SKIPPED, "No image for ${info.chip.title} in this firmware")
            return
        }
        task(address, TaskState.RUNNING, "Connecting (${info.chip.title} image)")
        if (set.version != null && info.version >= set.version) {
            task(address, TaskState.DONE, "Already on ${info.version}")
            return
        }
        if (image.bytes.size > info.otaMaxSize) {
            task(
                address, TaskState.FAILED,
                "The image (${image.bytes.size / 1024} KB) does not fit the module's update partition " +
                    "(${info.otaMaxSize / 1024} KB). Flash it once over USB with the Minimal SPIFFS partition scheme."
            )
            return
        }
        // Scanning competes with the transfer for the radio.
        scanner.stop()
        task(address, TaskState.RUNNING, "Sending", 0f)
        withModule(address) { c ->
            c.sendFirmware(image.bytes) { p -> task(address, TaskState.RUNNING, "Sending", p) }
        }
        bleLock.withLock { closeConnection() }
        val sentAt = SystemClock.elapsedRealtime()
        task(address, TaskState.RUNNING, "Restarting")
        scanner.start()
        // The module reboots into the new firmware and advertises its version again.
        var seen: FoundModule? = null
        while (SystemClock.elapsedRealtime() - sentAt < 60_000) {
            delay(500)
            val m = modules.value[address]
            if (m != null && m.lastSeenMs > sentAt + 2_000) {
                seen = m
                break
            }
        }
        when {
            seen == null -> task(address, TaskState.FAILED, "Sent, but the module did not come back within a minute")
            set.version != null && seen.version != set.version ->
                task(address, TaskState.FAILED, "The module came back on ${seen.version}: the new firmware did not start and was rolled back")
            else -> task(address, TaskState.DONE, "Updated to ${seen.version ?: "the new firmware"}")
        }
    }

    private fun task(address: String, state: TaskState, text: String, progress: Float? = null) {
        _tasks.update { it + (address to ModuleTask(state, text, progress)) }
    }

    fun clearTasks() {
        if (_busy.value == null) _tasks.value = emptyMap()
    }

    // ---- Wi-Fi and password for all modules ---------------------------------

    /**
     * Writes the Wi-Fi network (and optionally a new module password) to every
     * module in range and restarts them. Nothing is restarted unless every
     * module took the new settings, so the car is never left half-configured.
     */
    fun applyNetwork(ssid: String, wifiPassword: String, newPassword: String?) {
        if (_busy.value != null) return
        try {
            Protocol.wifiPayload(ssid, wifiPassword)
            if (newPassword != null) Protocol.passwordPayload(newPassword)
        } catch (e: IllegalArgumentException) {
            _message.value = e.message
            return
        }
        val targets = sortedModules(modules.value).filter { it.role != Role.UNASSIGNED }.sortedBy { if (it.role == Role.MASTER) 1 else 0 }
        if (targets.isEmpty()) {
            _message.value = "No modules in range"
            return
        }
        _busy.value = "Setting up Wi-Fi"
        keepVisible = targets.map { it.address }.toSet()
        _tasks.value = targets.associate { it.address to ModuleTask(TaskState.WAITING, "Waiting") }
        viewModelScope.launch {
            try {
                var failed = false
                val oldPassword = _password.value
                // From here on a module may have either password.
                if (newPassword != null && newPassword != oldPassword) rememberPassword(oldPassword, newPassword)
                for (target in targets) {
                    task(target.address, TaskState.RUNNING, "Writing settings")
                    try {
                        withModule(target.address) {
                            it.setWifi(ssid, wifiPassword)
                            if (newPassword != null && it.password != newPassword) it.setPassword(newPassword)
                        }
                        task(target.address, TaskState.RUNNING, "Saved, waiting for the others")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed = true
                        task(target.address, TaskState.FAILED, e.message ?: "Failed")
                    }
                    bleLock.withLock { closeConnection() }
                }
                if (newPassword != null && newPassword != oldPassword)
                    rememberPassword(newPassword, if (failed) oldPassword else null)
                if (failed) {
                    _message.value = "Some modules were not set up. Nothing was restarted: bring them in range and apply again."
                    return@launch
                }
                for (target in targets) {
                    try {
                        withModule(target.address) { it.request(Protocol.OP_REBOOT) }
                        task(target.address, TaskState.DONE, "Saved, restarting")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        task(target.address, TaskState.FAILED, "Saved, but restart it by hand: ${e.message}")
                    }
                    bleLock.withLock { closeConnection() }
                }
            } finally {
                keepVisible = emptySet()
                _busy.value = null
            }
        }
    }

    override fun onCleared() {
        scanner.stop()
        connection?.close()
    }
}
