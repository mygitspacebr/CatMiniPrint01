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
import android.os.Build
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
 *
 * A sequência de impressão segue o projeto Cat-Printer (NaitLee):
 * preparar -> linhas de bitmap -> finalizar, respeitando o controle
 * de fluxo (pausa/retomada) que a impressora envia por notificação.
 */
class CatPrinter(private val context: Context) {

    var onLog: ((String) -> Unit)? = null
    var onConnected: ((String) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    /** Modelo selecionado na tela (MXW01, GB01, GB02, GB03, MX05, MX06, MX10). */
    var model: String = "MXW01"

    /**
     * Modelos novos usam um prefixo 0x12 no comando de início de impressão.
     * A MXW01 é um modelo novo; os GB/GT antigos não usam o prefixo.
     */
    var newKind: Boolean = true

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    private var gatt: BluetoothGatt? = null
    private var dataChar: BluetoothGattCharacteristic? = null
    private var scanning = false
    private val foundDevices = LinkedHashMap<String, BluetoothDevice>()

    @Volatile
    private var paused = false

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
        paused = false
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
                paused = false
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
                        if (Build.VERSION.SDK_INT >= 33) {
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
            // Controle de fluxo: a impressora pede pausa ou libera o envio.
            if (value.contentEquals(CatProtocol.FLOW_PAUSE)) {
                paused = true
                log("Impressora pediu pausa (buffer cheio).")
            } else if (value.contentEquals(CatProtocol.FLOW_RESUME)) {
                paused = false
                log("Impressora liberou o envio.")
            } else {
                log("Resposta da impressora: " + value.joinToString(" ") { "%02X".format(it) })
            }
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
            val ok = g.writeCharacteristic(c)
            if (!ok) log("Escrita BLE recusada pelo Android.")
            ok
        } catch (e: Exception) {
            log("Erro de escrita BLE: ${e.message}")
            false
        }
    }

    /** Espera a impressora liberar o envio (controle de fluxo), no máx. 10 s. */
    private fun waitIfPaused() {
        var waited = 0
        while (paused && waited < 10_000) {
            Thread.sleep(200)
            waited += 200
        }
        if (paused) {
            log("A impressora continua pausada após 10 s; seguindo mesmo assim.")
            paused = false
        }
    }

    private fun sendCommand(bytes: ByteArray, label: String) {
        waitIfPaused()
        val ok = writeRaw(bytes)
        if (!ok) log("Falha ao enviar: $label")
        Thread.sleep(20)
    }

    // ---------------- Sequência de impressão ----------------

    /** Comandos iniciais de uma impressão (igual ao projeto Cat-Printer). */
    private fun preparePrint() {
        sendCommand(CatProtocol.getStatePacket(), "estado")
        sendCommand(CatProtocol.startPrintingPacket(newKind), "iniciar impressão")
        sendCommand(CatProtocol.setDpiPacket(), "DPI 200")
        sendCommand(CatProtocol.setSpeedPacket(32), "velocidade 32")
        sendCommand(CatProtocol.setEnergyPacket(0x3000), "energia")
        sendCommand(CatProtocol.applyEnergyPacket(), "aplicar energia")
        sendCommand(CatProtocol.updateDevicePacket(), "atualizar")
        sendCommand(CatProtocol.LATTICE_START, "início do lattice")
    }

    /** Comandos finais de uma impressão. */
    private fun finishPrint() {
        sendCommand(CatProtocol.LATTICE_END, "fim do lattice")
        sendCommand(CatProtocol.setSpeedPacket(8), "velocidade 8")
        sendCommand(CatProtocol.feedPacket(128), "avanço de papel")
        sendCommand(CatProtocol.getStatePacket(), "estado")
    }

    /** Teste isolado: só avança o papel, sem imprimir nada. */
    fun testFeed() {
        if (!isConnected) {
            log("Não conectado a nenhuma impressora.")
            return
        }
        log("Testando avanço de papel…")
        val ok = writeRaw(CatProtocol.feedPacket(128))
        log(if (ok) "Comando de avanço enviado." else "Falha ao enviar o avanço.")
    }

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
            preparePrint()
            for (line in lines) {
                waitIfPaused()
                val ok = writeRaw(CatProtocol.buildPacket(CatProtocol.CMD_DATA_LINE, line))
                if (!ok) {
                    log("Falha ao enviar uma linha da imagem.")
                    return
                }
                Thread.sleep(15)
            }
            finishPrint()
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
                writeRaw(CatProtocol.feedPacket(16))
                Thread.sleep(300)
            }
        }
        log("Lote concluído.")
    }
}
