package com.lucescuy.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.lucescuy.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bleController: BleLightsController
    private val uiHandler = Handler(Looper.getMainLooper())

    private var hasAutoRequestedPermissions = false
    private var isManualPermissionRequest = false
    private var isBtReceiverRegistered = false
    private var transientNoticeActive = false

    private val clearTransientNoticeRunnable = Runnable {
        transientNoticeActive = false
        refreshNoticeBanner()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val wasManual = isManualPermissionRequest
        isManualPermissionRequest = false
        val allGranted = results.values.isNotEmpty() && results.values.all { it }
        refreshNoticeBanner()
        if (allGranted) {
            if (bleController.isBluetoothEnabled()) {
                bleController.connectOrReconnect()
            }
        } else if (wasManual) {
            val perms = bleController.requiredPermissions()
            val canStillPrompt = perms.any {
                ActivityCompat.shouldShowRequestPermissionRationale(this, it)
            }
            if (!canStillPrompt) {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
                runCatching { startActivity(intent) }
            }
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshNoticeBanner()
        if (bleController.hasRequiredPermissions() && bleController.isBluetoothEnabled()) {
            bleController.connectOrReconnect()
        }
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    refreshNoticeBanner()
                    if (bleController.hasRequiredPermissions()) {
                        bleController.connectOrReconnect()
                    }
                }
                BluetoothAdapter.STATE_OFF,
                BluetoothAdapter.STATE_TURNING_OFF -> {
                    bleController.releaseBleSlot()
                    refreshNoticeBanner()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        bleController = BleLightsController(
            context = this,
            onConnectionStateChanged = { state ->
                renderConnectionState(state)
                if (state == BleConnectionState.CONNECTED) {
                    transientNoticeActive = false
                    uiHandler.removeCallbacks(clearTransientNoticeRunnable)
                }
                refreshNoticeBanner()
            },
            onLightsStateChanged = { state ->
                renderLightsState(state)
            },
            onIssueDetected = {
                refreshNoticeBanner()
            }
        )

        setupInteractions()
        renderConnectionState(bleController.connectionState)
        renderLightsState(bleController.lightsState)
    }

    override fun onStart() {
        super.onStart()
        registerBluetoothReceiver()

        if (!bleController.isBleSupported()) {
            refreshNoticeBanner()
            return
        }

        if (!bleController.hasRequiredPermissions()) {
            refreshNoticeBanner()
            if (!hasAutoRequestedPermissions) {
                hasAutoRequestedPermissions = true
                permissionLauncher.launch(bleController.requiredPermissions())
            }
            return
        }

        refreshNoticeBanner()
        if (bleController.isBluetoothEnabled() && bleController.isLocationEnabledForLegacyScan()) {
            // Reconexión automática al abrir o volver a primer plano
            bleController.connectOrReconnect()
        }
    }

    override fun onStop() {
        unregisterBluetoothReceiver()
        uiHandler.removeCallbacks(clearTransientNoticeRunnable)
        transientNoticeActive = false
        // Liberar limpiamente el cupo BLE para otros celulares al pasar a segundo plano
        bleController.releaseBleSlot()
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.action == MotionEvent.ACTION_DOWN) {
            bleController.notifyUserInteraction()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setupInteractions() {
        // Píldora superior de estado BLE: tocarla fuerza reconexión (o resuelve permisos/BT)
        binding.bleStatusPill.setOnClickListener {
            handleReconnectOrResolveIssue()
        }

        // Aviso breve: tocarlo permite conceder permisos o encender Bluetooth
        binding.tvNoticeBanner.setOnClickListener {
            handleNoticeBannerTap()
        }

        // Filas tocables completas para alternar cada canal (1:T, 2:T, 3:T)
        binding.rowKitchen.setOnClickListener {
            handleChannelTap(1)
        }
        binding.rowLiving.setOnClickListener {
            handleChannelTap(2)
        }
        binding.rowLight3.setOnClickListener {
            handleChannelTap(3)
        }

        // Botones inferiores globales (ALL:1 y ALL:0)
        binding.btnAllOn.setOnClickListener {
            if (!bleController.turnAllOn()) {
                showDisconnectedHintAndTryReconnect()
            }
        }
        binding.btnAllOff.setOnClickListener {
            if (!bleController.turnAllOff()) {
                showDisconnectedHintAndTryReconnect()
            }
        }
    }

    private fun handleChannelTap(channel: Int) {
        if (!bleController.toggleChannel(channel)) {
            showDisconnectedHintAndTryReconnect()
        }
    }

    private fun showDisconnectedHintAndTryReconnect() {
        if (!bleController.isBleSupported() ||
            !bleController.hasRequiredPermissions() ||
            !bleController.isBluetoothEnabled() ||
            !bleController.isLocationEnabledForLegacyScan()
        ) {
            refreshNoticeBanner()
            return
        }

        showTransientNotice(getString(R.string.notice_not_connected))
        if (bleController.connectionState == BleConnectionState.DISCONNECTED) {
            bleController.connectOrReconnect()
        }
    }

    private fun handleReconnectOrResolveIssue() {
        if (!bleController.isBleSupported()) {
            refreshNoticeBanner()
            return
        }
        if (!bleController.hasRequiredPermissions()) {
            requestOrOpenPermissionSettings()
            return
        }
        if (!bleController.isBluetoothEnabled()) {
            promptEnableBluetooth()
            return
        }
        if (!bleController.isLocationEnabledForLegacyScan()) {
            openLocationSettings()
            return
        }
        transientNoticeActive = false
        uiHandler.removeCallbacks(clearTransientNoticeRunnable)
        refreshNoticeBanner()
        bleController.connectOrReconnect()
    }

    private fun handleNoticeBannerTap() {
        if (!bleController.isBleSupported()) return
        if (!bleController.hasRequiredPermissions()) {
            requestOrOpenPermissionSettings()
            return
        }
        if (!bleController.isBluetoothEnabled()) {
            promptEnableBluetooth()
            return
        }
        if (!bleController.isLocationEnabledForLegacyScan()) {
            openLocationSettings()
            return
        }
        bleController.connectOrReconnect()
    }

    private fun requestOrOpenPermissionSettings() {
        hasAutoRequestedPermissions = true
        isManualPermissionRequest = true
        permissionLauncher.launch(bleController.requiredPermissions())
    }

    @SuppressLint("MissingPermission")
    private fun promptEnableBluetooth() {
        if (!bleController.hasRequiredPermissions()) {
            requestOrOpenPermissionSettings()
            return
        }
        val enableBtIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
        runCatching {
            enableBluetoothLauncher.launch(enableBtIntent)
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
    }

    private fun openLocationSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
    }

    private fun showTransientNotice(message: String) {
        transientNoticeActive = true
        binding.tvNoticeBanner.text = message
        binding.tvNoticeBanner.visibility = View.VISIBLE
        uiHandler.removeCallbacks(clearTransientNoticeRunnable)
        uiHandler.postDelayed(clearTransientNoticeRunnable, 3_000L)
    }

    private fun refreshNoticeBanner() {
        val persistentIssue: String? = when {
            !bleController.isBleSupported() -> getString(R.string.notice_bt_unsupported)
            !bleController.hasRequiredPermissions() -> getString(R.string.notice_permissions_missing)
            !bleController.isBluetoothEnabled() -> getString(R.string.notice_bt_disabled)
            !bleController.isLocationEnabledForLegacyScan() -> getString(R.string.notice_location_disabled)
            else -> null
        }

        if (persistentIssue != null) {
            transientNoticeActive = false
            uiHandler.removeCallbacks(clearTransientNoticeRunnable)
            binding.tvNoticeBanner.text = persistentIssue
            binding.tvNoticeBanner.visibility = View.VISIBLE
        } else if (!transientNoticeActive) {
            binding.tvNoticeBanner.visibility = View.GONE
        }
    }

    private fun renderConnectionState(state: BleConnectionState) {
        when (state) {
            BleConnectionState.CONNECTED -> {
                binding.bleStatusPill.setBackgroundResource(R.drawable.bg_ble_connected)
                binding.bleStatusDot.setBackgroundResource(R.drawable.bg_dot_connected)
                binding.bleStatusText.text = getString(R.string.ble_connected)
                binding.bleStatusText.setTextColor(
                    ContextCompat.getColor(this, R.color.green_text)
                )
            }
            BleConnectionState.SCANNING -> {
                binding.bleStatusPill.setBackgroundResource(R.drawable.bg_ble_scanning)
                binding.bleStatusDot.setBackgroundResource(R.drawable.bg_dot_scanning)
                binding.bleStatusText.text = getString(R.string.ble_scanning)
                binding.bleStatusText.setTextColor(
                    ContextCompat.getColor(this, R.color.amber_text)
                )
            }
            BleConnectionState.DISCONNECTED -> {
                binding.bleStatusPill.setBackgroundResource(R.drawable.bg_ble_disconnected)
                binding.bleStatusDot.setBackgroundResource(R.drawable.bg_dot_disconnected)
                binding.bleStatusText.text = getString(R.string.ble_disconnected)
                binding.bleStatusText.setTextColor(
                    ContextCompat.getColor(this, R.color.red_text)
                )
            }
        }
    }

    private fun renderLightsState(state: LightsState) {
        applyRowStyle(
            row = binding.rowKitchen,
            iconBox = binding.iconBoxKitchen,
            icon = binding.iconKitchen,
            subtitle = binding.subtitleKitchen,
            pill = binding.pillKitchen,
            isOn = state.kitchenOn
        )
        applyRowStyle(
            row = binding.rowLiving,
            iconBox = binding.iconBoxLiving,
            icon = binding.iconLiving,
            subtitle = binding.subtitleLiving,
            pill = binding.pillLiving,
            isOn = state.livingOn
        )
        applyRowStyle(
            row = binding.rowLight3,
            iconBox = binding.iconBoxLight3,
            icon = binding.iconLight3,
            subtitle = binding.subtitleLight3,
            pill = binding.pillLight3,
            isOn = state.light3On
        )
    }

    private fun applyRowStyle(
        row: LinearLayout,
        iconBox: FrameLayout,
        icon: ImageView,
        subtitle: TextView,
        pill: TextView,
        isOn: Boolean
    ) {
        if (isOn) {
            row.setBackgroundResource(R.drawable.bg_row_card_active)
            iconBox.setBackgroundResource(R.drawable.bg_icon_on)
            ImageViewCompat.setImageTintList(
                icon,
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.green_text))
            )
            subtitle.text = getString(R.string.state_on_subtitle)
            subtitle.setTextColor(ContextCompat.getColor(this, R.color.text_active_green))
            pill.text = getString(R.string.pill_on)
            pill.setBackgroundResource(R.drawable.bg_pill_on)
            pill.setTextColor(ContextCompat.getColor(this, R.color.green_text))
        } else {
            row.setBackgroundResource(R.drawable.bg_row_card)
            iconBox.setBackgroundResource(R.drawable.bg_icon_off)
            ImageViewCompat.setImageTintList(
                icon,
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.gray_icon))
            )
            subtitle.text = getString(R.string.state_off_subtitle)
            subtitle.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            pill.text = getString(R.string.pill_off)
            pill.setBackgroundResource(R.drawable.bg_pill_off)
            pill.setTextColor(ContextCompat.getColor(this, R.color.gray_text))
        }
    }

    private fun registerBluetoothReceiver() {
        if (isBtReceiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(
            this,
            bluetoothStateReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        isBtReceiverRegistered = true
    }

    private fun unregisterBluetoothReceiver() {
        if (!isBtReceiverRegistered) return
        runCatching { unregisterReceiver(bluetoothStateReceiver) }
        isBtReceiverRegistered = false
    }
}
