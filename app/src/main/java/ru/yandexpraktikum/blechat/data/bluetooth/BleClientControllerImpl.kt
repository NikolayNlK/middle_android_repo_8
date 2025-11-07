package ru.yandexpraktikum.blechat.data.bluetooth

import android.Manifest
import android.bluetooth.*
import android.bluetooth.BluetoothGatt.GATT_SUCCESS
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.ActivityCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.yandexpraktikum.blechat.R
import ru.yandexpraktikum.blechat.domain.bluetooth.BleClientController
import ru.yandexpraktikum.blechat.domain.model.Message
import ru.yandexpraktikum.blechat.domain.model.ScannedBluetoothDevice
import ru.yandexpraktikum.blechat.presentation.notifications.NotificationsHelper
import ru.yandexpraktikum.blechat.utils.checkForConnectPermission
import ru.yandexpraktikum.blechat.utils.notifyCharUUID
import ru.yandexpraktikum.blechat.utils.serviceUUID
import ru.yandexpraktikum.blechat.utils.writeCharUUID
import javax.inject.Inject

class BleClientControllerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val bluetoothAdapter: BluetoothAdapter?,
    private val locationManager: LocationManager,
    private val viewModelScope: CoroutineScope,
    private val notificationsHelper: NotificationsHelper,
) : BleClientController {

    private val bleScanner by lazy {
        bluetoothAdapter?.bluetoothLeScanner
    }

    private val _isBluetoothEnabled = MutableStateFlow(false)
    override val isBluetoothEnabled: StateFlow<Boolean>
        get() = _isBluetoothEnabled.asStateFlow()

    private val _isLocationEnabled = MutableStateFlow(false)
    override val isLocationEnabled: StateFlow<Boolean>
        get() = _isLocationEnabled.asStateFlow()

    private var gatt: BluetoothGatt? = null

    init {
        updateBluetoothState()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            updateLocationState()
        }
    }

    override fun updateBluetoothState() {
        try {
            _isBluetoothEnabled.value = bluetoothAdapter?.isEnabled == true
        } catch (e: Exception) {
            Log.e("BLE", "Failed to initialize Bluetooth state", e)
        }
    }

    override fun updateLocationState() {
        try {
            _isLocationEnabled.value =
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) || locationManager.isProviderEnabled(
                    LocationManager.NETWORK_PROVIDER
                )
        } catch (e: Exception) {
            Log.e("BLE", "Failed to initialize Location state", e)
        }
    }

    private val _scannedDevices = MutableStateFlow<List<ScannedBluetoothDevice>>(emptyList())
    override val scannedDevices: StateFlow<List<ScannedBluetoothDevice>>
        get() = _scannedDevices.asStateFlow()

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            context.checkForConnectPermission {
                val bluetoothDevice = ScannedBluetoothDevice(
                    name = device.name,
                    address = device.address
                )
                _scannedDevices.update { devices ->
                    if (devices.none { it.address == bluetoothDevice.address }) {
                        devices + bluetoothDevice
                    } else devices
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            super.onScanFailed(errorCode)
            Log.e("BLE", "Scan failed with error code: $errorCode")
        }
    }

    override fun startScan() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_SCAN
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
        } else {
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) != PackageManager.PERMISSION_GRANTED ||
                ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_ADMIN
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
        }
        bleScanner?.startScan(scanCallback)
    }

    override fun stopScan() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_SCAN
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
        } else {
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) != PackageManager.PERMISSION_GRANTED ||
                ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_ADMIN
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
        }
        bleScanner?.stopScan(scanCallback)
        _scannedDevices.update {
            it.filter { device ->
                device.isConnected
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun connectToDevice(device: ScannedBluetoothDevice): Boolean {
        gatt = bluetoothAdapter
            ?.getRemoteDevice(device.address)
            ?.connectGatt(
                context,
                false,
                object : BluetoothGattCallback() {

                    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
                        super.onConnectionStateChange(gatt, status, newState)
                        if (gatt == null || status != GATT_SUCCESS)
                            return

                        when (newState) {
                            BluetoothProfile.STATE_CONNECTED -> {
                                gatt.discoverServices()

                                _scannedDevices.update {
                                    it.copyWithUpdatedDevice(gatt) { device ->
                                        device.copy(isConnected = true)
                                    }
                                }
                            }

                            BluetoothProfile.STATE_DISCONNECTED -> {
                                _scannedDevices.update {
                                    it.copyWithUpdatedDevice(gatt) { device ->
                                        device.copy(isConnected = false)
                                    }
                                }

                                closeConnection()
                            }
                        }
                    }

                    override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
                        super.onServicesDiscovered(gatt, status)
                        if (gatt == null || status != GATT_SUCCESS) return

                        gatt.getService(serviceUUID)?.getCharacteristic(notifyCharUUID).let { characteristic ->
                            gatt.setCharacteristicNotification(characteristic, true)
                        }
                    }

                    override fun onCharacteristicChanged(
                        gatt: BluetoothGatt?,
                        characteristic: BluetoothGattCharacteristic?
                    ) {
                        super.onCharacteristicChanged(gatt, characteristic)
                        if (gatt == null || characteristic?.uuid != notifyCharUUID) return

                        val message = String(characteristic.value, Charsets.UTF_8)

                        viewModelScope.launch {
                            notificationsHelper.notifyOnMessageReceived(
                                context.getString(R.string.new_message),
                                message
                            )
                        }

                        _scannedDevices.update {
                            it.copyWithUpdatedDevice(gatt) { device ->
                                device.copy(
                                    messages = device.messages + Message(
                                        message,
                                        device.address,
                                        false,
                                    )
                                )
                            }
                        }
                    }
                },
            )

        return gatt != null
    }

    private fun List<ScannedBluetoothDevice>.copyWithUpdatedDevice(
        gatt: BluetoothGatt,
        transform: (ScannedBluetoothDevice) -> ScannedBluetoothDevice,
    ) = copyWithUpdatedDevice(gatt.device, transform)

    private fun List<ScannedBluetoothDevice>.copyWithUpdatedDevice(
        device: BluetoothDevice,
        transform: (ScannedBluetoothDevice) -> ScannedBluetoothDevice,
    ) = copyWithUpdatedDevice(device.address, transform)

    private fun List<ScannedBluetoothDevice>.copyWithUpdatedDevice(
        address: String,
        transform: (ScannedBluetoothDevice) -> ScannedBluetoothDevice,
    ): List<ScannedBluetoothDevice> {
        for (i in 0 until size) {
            if (this[i].address == address) {
                return toMutableList().apply {
                    this[i] = transform(this[i])
                }
            }
        }

        return this
    }

    override suspend fun sendMessage(message: String, deviceAddress: String): Boolean =
        gatt?.getService(serviceUUID)?.getCharacteristic(writeCharUUID)?.let { characteristic ->
            val result = gatt?.writeCharacteristic(characteristic.apply {
                value = message.toByteArray(Charsets.UTF_8)
            }) ?: false

            if (result) {
                gatt?.let { gatt ->
                    _scannedDevices.update {
                        it.copyWithUpdatedDevice(gatt) { device ->
                            device.copy(
                                messages = device.messages + Message(
                                    message,
                                    device.address,
                                    true,
                                )
                            )
                        }
                    }
                }
            }

            result
        } ?: false

    override fun closeConnection() {
        gatt?.close()
        gatt = null
    }

    override fun release() {
        closeConnection()
    }
}