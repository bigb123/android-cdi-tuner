package com.tuner.cdituner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.tuner.cdituner.ui.theme.CDITunerTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

  private lateinit var connectionManager: ConnectionManager
  private lateinit var speedProvider: SpeedProvider
  private lateinit var dataLogger: DataLogger
  private lateinit var connectionPreferences: ConnectionPreferences
  private var deviceInfo by mutableStateOf<String?>(null)
  
  // Battery saver state (GPS disabled when true)
  private var batterySaverEnabled by mutableStateOf(false)
  
  // Track if the app was launched by USB attachment (to skip auto-connect from preferences)
  private var launchedByUsb = false

  // Bluetooth permission launcher for Android 12+
  private val bluetoothPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
  ) { permissions ->
    val allGranted = permissions.values.all { it }
    if (allGranted) {
      // Permissions granted, show device selector
      connectionManager.showBluetoothDeviceSelector()
    }
  }

  // Location permission launcher for GPS speedometer
  private val locationPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestPermission()
  ) { isGranted ->
    if (isGranted) {
      // Permission granted, start GPS updates
      speedProvider.startLocationUpdates()
    }
  }

  // Storage permission launcher (Android 9 only — needed to write to /Documents).
  private val storagePermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
  ) { /* result ignored; user will retry save if they denied */ }

  /**
   * Auto-save the timing map we just read from the CDI to a fixed slot so the
   * user can roll back to "what was on the CDI when we last read it".
   * Runs in the background; errors are swallowed.
   */
  private fun autoSaveMap(map: List<TimingPoint>) {
    if (map.isEmpty()) return
    lifecycleScope.launch {
      TimingMapStorage.save(
        context = this@MainActivity,
        name = TimingMapStorage.AUTO_SAVE_NAME,
        notes = "Automatic backup of the last map read from the CDI.",
        points = map
      )
    }
  }

  /**
   * Track the last timing map we auto-saved to avoid saving the exact same
   * map twice (e.g., across recompositions).
   */
  private var lastAutoSavedMap: List<TimingPoint>? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    // Keep screen on while app is running (essential for motorcycle gauge display)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

    // Initialize ConnectionManager
    connectionManager = ConnectionManager(this)
    
    // Initialize SpeedProvider for GPS speedometer
    speedProvider = SpeedProvider(this)
    
    // Initialize DataLogger for time-series logging
    dataLogger = DataLogger(this)
    dataLogger.loadFromFile() // Load previous session if available
    
    // Initialize preferences and load battery saver state
    connectionPreferences = ConnectionPreferences(this)
    batterySaverEnabled = connectionPreferences.isBatterySaverEnabled()

    // On Android 9 we need explicit storage permission to save/load maps in
    // /storage/emulated/0/Documents/. Request it once early so the feature
    // works without an extra prompt later. On Android 10+ this is a no-op.
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
      val needs = arrayOf(
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
        Manifest.permission.READ_EXTERNAL_STORAGE
      ).filter {
        ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
      }
      if (needs.isNotEmpty()) {
        storagePermissionLauncher.launch(needs.toTypedArray())
      }
    }

    // Check if launched by USB attachment
    launchedByUsb = handleIntent(intent)
    
    // If NOT launched by USB, auto-connect based on saved preferences
    if (!launchedByUsb) {
      connectionManager.autoConnectFromPreferences()
    }
    
    // Start GPS updates if permission is already granted AND battery saver is off
    if (!batterySaverEnabled && speedProvider.hasLocationPermission()) {
      speedProvider.startLocationUpdates()
    }

    setContent {
      CDITunerTheme {
        Surface(
          modifier = Modifier.fillMaxSize(),
          color = MaterialTheme.colorScheme.background
        ) {
          MainScreen()
        }
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleIntent(intent)
  }

  /**
   * Handle incoming intent.
   * Returns true if the intent was a USB device attachment (app was auto-started by USB).
   */
  private fun handleIntent(intent: Intent): Boolean {
    if (UsbManager.ACTION_USB_DEVICE_ATTACHED == intent.action) {
      val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
      } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
      }
      device?.let {
        deviceInfo = "USB Device Detected - VID: ${it.vendorId}, PID: ${it.productId}"
        // Auto-connect to USB when device is attached
        connectionManager.connectUsb()
        return true
      }
    }
    return false
  }

  @Composable
  fun MainScreen() {
    val connectionType by connectionManager.connectionType.collectAsState()
    val connectionStatus by connectionManager.connectionStatus.collectAsState()
    val cdiData by connectionManager.receivedData.collectAsState()
    val timingMap by connectionManager.timingMap.collectAsState()
    val timingMapStatus by connectionManager.timingMapStatus.collectAsState()
    
    // GPS speed data
    val speedKmh by speedProvider.speedKmh.collectAsState()
    val hasGpsFix by speedProvider.hasGpsFix.collectAsState()
    
    // Data logger state
    val logDataPoints by dataLogger.dataPoints.collectAsState()
    val isRecording by dataLogger.isRecording.collectAsState()
    
    // Tab state - 0 = Gauges, 1 = Timing, 2 = Logging
    var selectedTab by remember { mutableIntStateOf(0) }
    
    // Connection settings menu state
    var showConnectionMenu by remember { mutableStateOf(false) }
    
    // Request location permission when Gauges tab is selected (only if battery saver is off)
    LaunchedEffect(selectedTab, batterySaverEnabled) {
      if (selectedTab == 0 && !batterySaverEnabled && !speedProvider.hasLocationPermission()) {
        requestLocationPermission()
      }
    }
    
    // Trigger timing map read when Timing tab is selected
    LaunchedEffect(selectedTab) {
      if (selectedTab == 1) {
        connectionManager.readTimingMapIfNeeded()
      }
    }

    // Auto-save every fresh timing map that arrives from the CDI to a
    // fixed "Last read from CDI" slot. Acts as a safety-net backup so the
    // user can always recover the original tune.
    LaunchedEffect(timingMap) {
      val map = timingMap
      if (map != null && map.isNotEmpty() && map != lastAutoSavedMap) {
        lastAutoSavedMap = map
        autoSaveMap(map)
      }
    }

    // Log data when recording and new CDI data arrives
    LaunchedEffect(cdiData, speedKmh, isRecording) {
      val data = cdiData // Local copy for smart cast
      if (isRecording && data != null) {
        dataLogger.addDataPoint(
          rpm = data.rpm,
          speedKmh = speedKmh,
          timingAngle = data.timingAngle
        )
      }
    }

    Column(
      modifier = Modifier.fillMaxSize()
    ) {
      // Top bar with connection status and settings menu
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        // Connection status indicator (compact)
        Text(
          text = connectionStatus,
          style = MaterialTheme.typography.bodySmall,
          color = when {
            connectionStatus.contains("Connected") -> MaterialTheme.colorScheme.primary
            connectionStatus.contains("Error") || connectionStatus.contains("failed") -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
          }
        )
        
        // Settings menu button
        Box {
          IconButton(onClick = { showConnectionMenu = true }) {
            Icon(
              imageVector = Icons.Default.Settings,
              contentDescription = "Connection Settings"
            )
          }
          
          // Dropdown menu for connection settings
          DropdownMenu(
            expanded = showConnectionMenu,
            onDismissRequest = { showConnectionMenu = false }
          ) {
            // USB Connect option
            DropdownMenuItem(
              text = {
                Text(
                  if (connectionType == ConnectionManager.ConnectionType.USB) "✓ USB (Connected)" else "USB"
                )
              },
              onClick = {
                connectionManager.connectUsb()
                showConnectionMenu = false
              },
              enabled = connectionType != ConnectionManager.ConnectionType.USB
            )
            
            // Bluetooth Connect option
            DropdownMenuItem(
              text = {
                Text(
                  if (connectionType == ConnectionManager.ConnectionType.BLUETOOTH) "✓ Bluetooth (Connected)" else "Bluetooth"
                )
              },
              onClick = {
                if (checkBluetoothPermissions()) {
                  connectionManager.showBluetoothDeviceSelector()
                } else {
                  requestBluetoothPermissions()
                }
                showConnectionMenu = false
              },
              enabled = connectionType != ConnectionManager.ConnectionType.BLUETOOTH
            )
            
            // Disconnect option (only show when connected)
            if (connectionType != ConnectionManager.ConnectionType.NONE) {
              HorizontalDivider()
              DropdownMenuItem(
                text = { Text("Disconnect", color = MaterialTheme.colorScheme.error) },
                onClick = {
                  connectionManager.disconnect()
                  showConnectionMenu = false
                }
              )
            }
          }
        }
      }

      // Tab Row for switching between Gauges, Timing, and Logging
      TabRow(
        selectedTabIndex = selectedTab,
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.primary
      ) {
        Tab(
          selected = selectedTab == 0,
          onClick = { selectedTab = 0 },
          text = { Text("⏱ Gauges") }
        )
        Tab(
          selected = selectedTab == 1,
          onClick = { selectedTab = 1 },
          text = { Text("💥 Timing") }
        )
        Tab(
          selected = selectedTab == 2,
          onClick = { selectedTab = 2 },
          text = { Text("📈 Logging") }
        )
      }

      // Content area based on selected tab
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .weight(1f)
      ) {
        when (selectedTab) {
          0 -> {
            // Gauges Screen with GPS speed
            GaugesScreen(
              cdiData = cdiData,
              speedKmh = speedKmh,
              hasGpsFix = hasGpsFix,
              batterySaverEnabled = batterySaverEnabled,
              onBatterySaverChanged = { enabled ->
                batterySaverEnabled = enabled
                connectionPreferences.setBatterySaverEnabled(enabled)
                if (enabled) {
                  speedProvider.stopLocationUpdates()
                } else if (speedProvider.hasLocationPermission()) {
                  speedProvider.startLocationUpdates()
                } else {
                  requestLocationPermission()
                }
              },
              modifier = Modifier.fillMaxSize()
            )
          }
          1 -> {
            // Timing Curve Screen
            TimingScreen(
              timingMap = timingMap,
              statusMessage = timingMapStatus,
              currentRpm = cdiData?.rpm,
              onRefresh = { connectionManager.refreshTimingMap() },
              onLockWithChanges = { updatedMap ->
                // Write the updated timing map to CDI when user locks the chart (saves changes)
                connectionManager.writeTimingMap(updatedMap)
              },
              onApplyLoadedMap = { loadedPoints ->
                // User picked a saved map from the catalog and confirmed
                // "Apply" — push the whole map to the CDI.
                connectionManager.writeTimingMap(loadedPoints)
              },
              modifier = Modifier.fillMaxSize()
            )
          }
          2 -> {
            // Logging Screen with time-series chart
            LoggingScreen(
              dataPoints = logDataPoints,
              isRecording = isRecording,
              onStartRecording = { dataLogger.startRecording() },
              onStopRecording = { dataLogger.stopRecording() },
              onClearData = { dataLogger.clearData() },
              modifier = Modifier.fillMaxSize()
            )
          }
        }
      }
    }
  }

  private fun checkBluetoothPermissions(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(
        this,
        Manifest.permission.BLUETOOTH_CONNECT
      ) == PackageManager.PERMISSION_GRANTED
    } else {
      // For Android 11 and below, permissions are granted at install time
      true
    }
  }

  private fun requestBluetoothPermissions() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      bluetoothPermissionLauncher.launch(
        arrayOf(
          Manifest.permission.BLUETOOTH_CONNECT,
          Manifest.permission.BLUETOOTH_SCAN
        )
      )
    }
  }

  private fun requestLocationPermission() {
    locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
  }

  override fun onDestroy() {
    super.onDestroy()
    connectionManager.cleanup()
    speedProvider.cleanup()
  }
}
