package com.example.catminiprint

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import java.util.UUID

/** Um item da fila de impressão em lote. */
sealed class PrintItem {
    data class Text(val text: String) : PrintItem()
    data class Image(val bitmap: Bitmap) : PrintItem()
    data class Qr(val content: String) : PrintItem()
}

/**
 * Gerencia a conexão Bluetooth LE com a impressora e o envio dos dados
 * no protocolo Cat Printer. Todas as operações de impressão devem rodar
 * fora da thread principal (elas fazem pausas entre linhas).
 */
class CatPrinter(private val context: Context) {

    var onLog: ((String) -> Unit)? = null
    var onConnected: ((String) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    /** Modelo selecionado na tela (MXW01, GB01, GB02, GB03, MX05, MX06, MX10). */
    var model: String = "MXW01"
    private val isMx10: Boolean get() = model == "MX10"

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    private var gatt: BluetoothGatt? = null
    private var dataChar: BluetoothGattCharacteristic? = null
    private var scanning = false
    private val foundDevices = LinkedHashMap<String, BluetoothDevice>()

    val isConnected: Boolean get() = gatt != null && dataChar != null

    private fun log(msg: String) {
        onLog?.invoke(msg)
    }

    // ---------------- Busca BLE ----------------

    @SuppressLint("MissingPermission")
    fun startScan(onDone: (List<BluetoothDevice>) -> Unit) {
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            log("Scanner BLE indisponível neste aparelho.")
            onDone(emptyList())
            return
        }
        foundDevices.clear()
        scanning = true
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, scanCallback)
        } catch (e: Exception) {
            log("Erro ao iniciar a busca: ${e.message}")
            scanning = false
            onDone(emptyList())
            return
        }
        Handler(Looper.getMainLooper()).postDelayed({
            stopScan()
            onDone(foundDevices.values.toList())
        }, 10_000)
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            // Ignora: o scanner pode já estar parado.
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = device.name ?: return
            val services = result.scanRecord?.serviceUuids?.map { it.uuid.toString() } ?: emptyList()
            val isCat = services.any { it.startsWith("0000ae30") } ||
                name.startsWith("MX") || name.startsWith("GB") ||
                name.startsWith("GT") || name.startsWith("YT")
            if (isCat && !foundDevices.containsKey(device.address)) {
                foundDevices[device.address] = device
                log("Encontrada: $name (${device.address})")
            }
        }

        override fun onScanFailed(errorCode: Int) {
            log("Falha na busca BLE: $errorCode")
        }
    }

    // ---------------- Conexão ----------------

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        if (gatt != null) disconnect()
        log("Conectando em ${device.name} (${device.address})…")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            // Ignora.
        }
        gatt = null
        dataChar = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("Conectado. Pedindo MTU e descobrindo serviços…")
                gatt.requestMtu(256)
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                dataChar = null
                this@CatPrinter.gatt = null
                log("Desconectado.")
                onDisconnected?.invoke()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            log("MTU negociado: $mtu")
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val service = gatt.getService(UUID.fromString(CatProtocol.SERVICE_UUID_STR))
            if (service == null) {
                log("Serviço ae30 não encontrado nesta impressora.")
                return
            }
            dataChar = service.getCharacteristic(UUID.fromString(CatProtocol.CHAR_DATA_UUID_STR))
            val notifyChar = service.getCharacteristic(UUID.fromString(CatProtocol.CHAR_NOTIFY_UUID_STR))
            if (notifyChar != null) {
                try {
                    gatt.setCharacteristicNotification(notifyChar, true)
                    val desc = notifyChar.getDescriptor(
                        UUID.fromString("00002902-0000-1000-8000-00805f9a34fb")
                    )
                    if (desc != null) {
                        @Suppress("DEPRECATION")
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            gatt.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        } else {
                            desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            gatt.writeDescriptor(desc)
                        }
                    }
                } catch (e: Exception) {
                    log("Não consegui ativar notificações: ${e.message}")
                }
            }
            if (dataChar == null) {
                log("Característica ae01 não encontrada nesta impressora.")
                return
            }
            log("Pronta para imprimir.")
            try {
                writeRaw(CatProtocol.getStatePacket())
            } catch (e: Exception) {
                // Ignora: a consulta de estado é opcional.
            }
            onConnected?.invoke(gatt.device?.name ?: "impressora")
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            log("Resposta da impressora: " + value.joinToString(" ") { "%02X".format(it) })
        }
    }

    // ---------------- Escrita ----------------

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    @Synchronized
    private fun writeRaw(bytes: ByteArray): Boolean {
        val g = gatt ?: return false
        val c = dataChar ?: return false
        return try {
            c.value = bytes
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            g.writeCharacteristic(c)
        } catch (e: Exception) {
            log("Erro de escrita BLE: ${e.message}")
            false
        }
    }

    private fun writePacket(cmd: Byte, data: ByteArray): Boolean =
        writeRaw(CatProtocol.buildPacket(cmd, data))

    // ---------------- Impressão ----------------

    /**
     * Imprime um bitmap (qualquer tamanho). Aplica rotação e ajuste para
     * 384 px de largura. Deve rodar fora da thread principal.
     */
    fun printBitmap(bitmap: Bitmap, rotationDegrees: Int) {
        if (!isConnected) {
            log("Não conectado a nenhuma impressora.")
            return
        }
        try {
            val rotated = CatProtocol.rotateBitmap(bitmap, rotationDegrees)
            val scaled = CatProtocol.scaleToWidth(rotated)
            val lines = CatProtocol.bitmapToScanlines(scaled)
            log("Imprimindo ${lines.size} linhas…")
            writePacket(CatProtocol.CMD_SET_QUALITY, byteArrayOf(0x33))
            writePacket(CatProtocol.CMD_SET_DRAWING_MODE, byteArrayOf(0x00))
            writeRaw(CatProtocol.LATTICE_START)
            for (line in lines) {
                writePacket(CatProtocol.CMD_DATA_LINE, line)
                Thread.sleep(7)
            }
            writeRaw(CatProtocol.LATTICE_END)
            writeRaw(CatProtocol.feedPacket(24, isMx10))
            log("Impressão concluída.")
        } catch (e: Exception) {
            log("Falha ao imprimir: ${e.message}")
        }
    }

    fun printText(text: String, rotationDegrees: Int, density: Float) {
        val bitmap = CatProtocol.renderTextToBitmap(text, 36f, density)
        printBitmap(bitmap, rotationDegrees)
    }

    fun printQr(content: String, rotationDegrees: Int) {
        val bitmap = CatProtocol.qrToBitmap(content)
        if (bitmap == null) {
            log("Não consegui gerar o QR Code.")
            return
        }
        printBitmap(bitmap, rotationDegrees)
    }

    /** Imprime todos os itens da fila em sequência, com avanço entre eles. */
    fun printBatch(items: List<PrintItem>, rotationDegrees: Int, density: Float) {
        if (!isConnected) {
            log("Não conectado a nenhuma impressora.")
            return
        }
        if (items.isEmpty()) {
            log("O lote está vazio.")
            return
        }
        log("Imprimindo lote com ${items.size} itens…")
        for ((index, item) in items.withIndex()) {
            log("Item ${index + 1} de ${items.size}…")
            when (item) {
                is PrintItem.Text -> printText(item.text, rotationDegrees, density)
                is PrintItem.Image -> printBitmap(item.bitmap, rotationDegrees)
                is PrintItem.Qr -> printQr(item.content, rotationDegrees)
            }
            if (index < items.size - 1) {
                writeRaw(CatProtocol.feedPacket(16, isMx10))
                Thread.sleep(300)
            }
        }
        log("Lote concluído.")
    }
}
