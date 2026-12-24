package io.github.alexaprm.tal

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.alexaprm.tal.ui.DiagnosticsScreen
import io.github.alexaprm.tal.ui.LightsScreen
import io.github.alexaprm.tal.ui.ModulesScreen
import io.github.alexaprm.tal.ui.TestScreen
import io.github.alexaprm.tal.ui.TalTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A simulated car, for trying the app without one.
        if (intent?.getBooleanExtra("demo", false) == true) Demo.enabled = true
        enableEdgeToEdge()
        setContent { TalTheme { App(vm) } }
    }
}

private val permissions =
    if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

@Composable
private fun App(vm: AppViewModel) {
    val context = LocalContext.current
    fun hasPermissions() = permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    var granted by remember { mutableStateOf(hasPermissions() || Demo.enabled) }
    var bluetoothOn by remember { mutableStateOf(vm.bluetoothOn) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var diagnosticsOf by rememberSaveable { mutableStateOf<String?>(null) }
    val busy by vm.busy.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val passwordPrompt by vm.passwordPrompt.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = hasPermissions()
    }
    val enableLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        bluetoothOn = vm.bluetoothOn
    }

    LaunchedEffect(Unit) { if (!granted) permissionLauncher.launch(permissions) }
    LaunchedEffect(granted, bluetoothOn) { if (granted && bluetoothOn) vm.startScan() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = hasPermissions() || Demo.enabled
        bluetoothOn = vm.bluetoothOn
        if (granted && bluetoothOn) vm.startScan()
    }
    // In the background the radio is released, unless an update or setup is running.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (vm.busy.value == null) {
            vm.stopScan()
            vm.disconnect()
        }
    }
    LaunchedEffect(tab) {
        if (tab != 3) vm.setTest(null)
        if (tab == 0) vm.disconnect()
    }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.messageShown()
        }
    }
    LocalView.current.keepScreenOn = busy != null

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Icons.Default.Build, null) }, label = { Text("Modules") })
                NavigationBarItem(tab == 1, { tab = 1 }, { Icon(Icons.Default.Star, null) }, label = { Text("Lights") }, enabled = busy == null)
                NavigationBarItem(tab == 2, { tab = 2 }, { Icon(Icons.Default.Info, null) }, label = { Text("Diagnostics") }, enabled = busy == null)
                NavigationBarItem(tab == 3, { tab = 3 }, { Icon(Icons.Default.PlayArrow, null) }, label = { Text("Test") }, enabled = busy == null)
            }
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                !granted -> Notice(
                    "The app finds and sets up the light modules over Bluetooth. Allow it to find nearby devices.",
                    "Allow",
                ) { permissionLauncher.launch(permissions) }

                !bluetoothOn -> Notice("Bluetooth is switched off.", "Switch on") {
                    enableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }

                tab == 0 -> ModulesScreen(vm) {
                    diagnosticsOf = it
                    tab = 2
                }

                tab == 1 -> LightsScreen(vm)
                tab == 3 -> TestScreen(vm)
                else -> DiagnosticsScreen(vm, diagnosticsOf) { diagnosticsOf = it }
            }
        }
    }

    if (passwordPrompt) PasswordDialog(onDismiss = { vm.dismissPasswordPrompt() }, onSet = { vm.setPassword(it) })
}

@Composable
private fun Notice(text: String, button: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = onClick) { Text(button) }
    }
}

@Composable
private fun PasswordDialog(onDismiss: () -> Unit, onSet: (String) -> Unit) {
    var value by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Module password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "The module did not accept the password this app has saved. Enter the password of your " +
                        "modules (the firmware default is ${Protocol.DEFAULT_PASSWORD}), then repeat the action.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value, { value = it }, label = { Text("Password") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSet(value) }, enabled = value.isNotEmpty()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
