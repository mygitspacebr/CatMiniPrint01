package com.example.catminiprint

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var printer: CatPrinter
    private val batch = mutableListOf<PrintItem>()
    private var pickedImageUri: Uri? = null
    private var foundDevices: List<BluetoothDevice> = emptyList()
    private var selectedDevice: BluetoothDevice? = null

    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var batchText: TextView
    private lateinit var editText: EditText
    private lateinit var editQr: EditText
    private lateinit var spinnerModel: Spinner
    private lateinit var spinnerRotation: Spinner
    private lateinit var spinnerDevice: Spinner
    private lateinit var checkNewKind: CheckBox
    private lateinit var imagePreview: ImageView

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results.values.all { it }) {
                appendLog("Permissões concedidas.")
            } else {
                appendLog("Permissões negadas. O app precisa de Bluetooth para funcionar.")
            }
        }

    private val enableBtLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                pickedImageUri = uri
                imagePreview.setImageURI(uri)
                appendLog("Imagem escolhida.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        printer = CatPrinter(this)
        printer.onLog = { msg -> runOnUiThread { appendLog(msg) } }
        printer.onConnected = { name ->
            runOnUiThread {
                statusText.text = getString(R.string.app_name) + " — conectado: " + name
                appendLog("Conectado: $name")
            }
        }
        printer.onDisconnected = {
            runOnUiThread {
                statusText.text = getString(R.string.status_disconnected)
                appendLog("Desconectado.")
            }
        }

        statusText = findViewById(R.id.statusText)
        logText = findViewById(R.id.logText)
        scrollLog = findViewById(R.id.scrollLog)
        batchText = findViewById(R.id.batchText)
        editText = findViewById(R.id.editText)
        editQr = findViewById(R.id.editQr)
        spinnerModel = findViewById(R.id.spinnerModel)
        spinnerRotation = findViewById(R.id.spinnerRotation)
        spinnerDevice = findViewById(R.id.spinnerDevice)
        checkNewKind = findViewById(R.id.checkNewKind)
        imagePreview = findViewById(R.id.imagePreview)

        // Modelos MX são os mais novos e usam o prefixo 0x12; GB/GT antigos não.
        spinnerModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                val model = spinnerModel.selectedItem.toString()
                checkNewKind.isChecked = model.startsWith("MX")
            }

            override fun onNothingSelected(parent: AdapterView<*>) {}
        }

        spinnerDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                selectedDevice = foundDevices.getOrNull(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>) {
                selectedDevice = null
            }
        }

        findViewById<Button>(R.id.btnScan).setOnClickListener { onScanClicked() }
        findViewById<Button>(R.id.btnConnect).setOnClickListener { onConnectClicked() }
        findViewById<Button>(R.id.btnDisconnect).setOnClickListener {
            printer.disconnect()
            statusText.text = getString(R.string.status_disconnected)
        }
        findViewById<Button>(R.id.btnTestFeed).setOnClickListener {
            Thread { printer.testFeed() }.start()
        }
        findViewById<Button>(R.id.btnPrintText).setOnClickListener { onPrintTextClicked() }
        findViewById<Button>(R.id.btnPickImage).setOnClickListener {
            pickImageLauncher.launch("image/*")
        }
        findViewById<Button>(R.id.btnPrintImage).setOnClickListener { onPrintImageClicked() }
        findViewById<Button>(R.id.btnPrintQr).setOnClickListener { onPrintQrClicked() }
        findViewById<Button>(R.id.btnAddTextBatch).setOnClickListener { onAddTextBatchClicked() }
        findViewById<Button>(R.id.btnAddQrBatch).setOnClickListener { onAddQrBatchClicked() }
        findViewById<Button>(R.id.btnAddImageBatch).setOnClickListener { onAddImageBatchClicked() }
        findViewById<Button>(R.id.btnPrintBatch).setOnClickListener { onPrintBatchClicked() }
        findViewById<Button>(R.id.btnClearBatch).setOnClickListener {
            batch.clear()
            updateBatchText()
            appendLog("Lote limpo.")
        }

        appendLog("Cat Mini Print pronto. Toque em Buscar impressora.")
        updateBatchText()
    }

    override fun onDestroy() {
        printer.disconnect()
        super.onDestroy()
    }

    // ---------------- Permissões e Bluetooth ----------------

    private fun ensurePermissions(): Boolean {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return false
        }
        return true
    }

    private fun bluetoothEnabled(): Boolean {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) {
            appendLog("Bluetooth não disponível neste aparelho.")
            return false
        }
        if (!adapter.isEnabled) {
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            appendLog("Ative o Bluetooth e toque em Buscar novamente.")
            return false
        }
        return true
    }

    // ---------------- Ações da tela ----------------

    private fun onScanClicked() {
        if (!ensurePermissions()) return
        if (!bluetoothEnabled()) return
        appendLog("Procurando impressoras por 10 segundos…")
        printer.startScan { devices ->
            runOnUiThread {
                foundDevices = devices
                val names = devices.map { it.name ?: it.address }
                val adapter = ArrayAdapter(
                    this,
                    android.R.layout.simple_spinner_item,
                    names.ifEmpty { listOf("Nenhuma impressora encontrada") }
                )
                adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                spinnerDevice.adapter = adapter
                if (devices.isEmpty()) {
                    appendLog("Nenhuma impressora encontrada. Confira se a MXW01 está ligada.")
                } else {
                    appendLog("Encontradas: ${names.joinToString(", ")}")
                }
            }
        }
    }

    private fun onConnectClicked() {
        val device = selectedDevice
        if (device == null) {
            Toast.makeText(this, "Toque em Buscar impressora primeiro.", Toast.LENGTH_SHORT).show()
            return
        }
        printer.model = spinnerModel.selectedItem.toString()
        printer.newKind = checkNewKind.isChecked
        appendLog("Modelo selecionado: ${printer.model} (novo: ${printer.newKind})")
        printer.connect(device)
    }

    private fun selectedRotation(): Int = when (spinnerRotation.selectedItemPosition) {
        1 -> 90
        2 -> 180
        3 -> 270
        else -> 0
    }

    private fun onPrintTextClicked() {
        val text = editText.text.toString()
        if (text.isBlank()) {
            Toast.makeText(this, "Digite um texto primeiro.", Toast.LENGTH_SHORT).show()
            return
        }
        val rotation = selectedRotation()
        val density = resources.displayMetrics.density
        Thread { printer.printText(text, rotation, density) }.start()
    }

    private fun onPrintImageClicked() {
        val uri = pickedImageUri
        if (uri == null) {
            Toast.makeText(this, "Escolha uma imagem primeiro.", Toast.LENGTH_SHORT).show()
            return
        }
        val rotation = selectedRotation()
        Thread {
            val bitmap = try {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) {
                null
            }
            if (bitmap == null) {
                runOnUiThread { appendLog("Não consegui ler a imagem escolhida.") }
            } else {
                printer.printBitmap(bitmap, rotation)
            }
        }.start()
    }

    private fun onPrintQrClicked() {
        val content = editQr.text.toString()
        if (content.isBlank()) {
            Toast.makeText(this, "Digite o conteúdo do QR Code.", Toast.LENGTH_SHORT).show()
            return
        }
        val rotation = selectedRotation()
        Thread { printer.printQr(content, rotation) }.start()
    }

    private fun onAddTextBatchClicked() {
        val text = editText.text.toString()
        if (text.isBlank()) {
            Toast.makeText(this, "Digite um texto primeiro.", Toast.LENGTH_SHORT).show()
            return
        }
        batch.add(PrintItem.Text(text))
        updateBatchText()
        appendLog("Texto adicionado ao lote (${batch.size} itens).")
    }

    private fun onAddQrBatchClicked() {
        val content = editQr.text.toString()
        if (content.isBlank()) {
            Toast.makeText(this, "Digite o conteúdo do QR Code.", Toast.LENGTH_SHORT).show()
            return
        }
        batch.add(PrintItem.Qr(content))
        updateBatchText()
        appendLog("QR Code adicionado ao lote (${batch.size} itens).")
    }

    private fun onAddImageBatchClicked() {
        val uri = pickedImageUri
        if (uri == null) {
            Toast.makeText(this, "Escolha uma imagem primeiro.", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val bitmap = try {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (bitmap == null) {
                    appendLog("Não consegui ler a imagem escolhida.")
                } else {
                    batch.add(PrintItem.Image(bitmap))
                    updateBatchText()
                    appendLog("Imagem adicionada ao lote (${batch.size} itens).")
                }
            }
        }.start()
    }

    private fun onPrintBatchClicked() {
        val items = batch.toList()
        if (items.isEmpty()) {
            Toast.makeText(this, "O lote está vazio.", Toast.LENGTH_SHORT).show()
            return
        }
        val rotation = selectedRotation()
        val density = resources.displayMetrics.density
        Thread { printer.printBatch(items, rotation, density) }.start()
    }

    // ---------------- Utilidades de tela ----------------

    private fun updateBatchText() {
        if (batch.isEmpty()) {
            batchText.text = getString(R.string.batch_empty)
            return
        }
        val sb = StringBuilder()
        for ((index, item) in batch.withIndex()) {
            val label = when (item) {
                is PrintItem.Text -> "Texto: " + item.text.take(30)
                is PrintItem.Image -> "Imagem"
                is PrintItem.Qr -> "QR: " + item.content.take(30)
            }
            sb.append("${index + 1}. $label\n")
        }
        batchText.text = sb.toString()
    }

    private fun appendLog(msg: String) {
        logText.append(msg + "\n")
        scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
    }
}
