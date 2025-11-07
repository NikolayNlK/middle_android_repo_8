package ru.yandexpraktikum.blechat.domain.bluetooth

import android.Manifest
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.flow.StateFlow
import ru.yandexpraktikum.blechat.domain.model.ScannedBluetoothDevice

interface BleClientController {
    val isBluetoothEnabled: StateFlow<Boolean>
    val isLocationEnabled: StateFlow<Boolean>
    val scannedDevices: StateFlow<List<ScannedBluetoothDevice>>

    fun updateLocationState()
    fun updateBluetoothState()

    fun startScan()
    fun stopScan()

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connectToDevice(device: ScannedBluetoothDevice): Boolean

    suspend fun sendMessage(message: String, deviceAddress: String): Boolean

    fun closeConnection()
    fun release()
}