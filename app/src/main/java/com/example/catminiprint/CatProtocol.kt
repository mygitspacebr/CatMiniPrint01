package com.example.catminiprint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlin.math.roundToInt

/**
 * Protocolo das mini impressoras térmicas "Cat Printer" (GB01, GB02, GB03,
 * MX05, MX06, MX10, MXW01 e similares), conforme engenharia reversa pública
 * do protocolo (projeto Cat-Printer de NaitLee, biblioteca Thermal_Printer
 * de bitbank2 e o script catprinter de rbaron).
 *
 * Transporte: Bluetooth Low Energy, serviço 0xae30, característica de
 * dados 0xae01 (escrita) e de notificação 0xae02.
 *
 * Pacote: 51 78 CMD 00 LEN_LO LEN_HI DATA... CRC8 FF
 * - LEN é little-endian (2 bytes).
 * - CRC-8 é calculado SOMENTE sobre o campo DATA, polinômio 0x07,
 *   valor inicial 0x00 (confirmado pelas sequências XOff/XOn do
 *   código-fonte original: DATA 0x10 -> CRC 0x70; DATA 0x00 -> CRC 0x00).
 * - Cada byte de dados de imagem tem os bits invertidos antes do envio.
 * - Largura útil: 384 pixels (48 bytes por linha), 1 bit por pixel.
 *
 * Sequência de impressão (igual à do projeto Cat-Printer):
 *   preparar: estado (0xA3) -> iniciar impressão (0xA3, com prefixo 0x12
 *     nos modelos novos) -> DPI 200 (0xA4, dado 50) -> velocidade
 *     (0xBD) -> energia (0xAF) -> aplicar energia (0xBE, dado 0x01) ->
 *     atualizar (0xA9) -> início do lattice (0xA6)
 *   dados: linhas de bitmap (0xA2, 48 bytes cada), respeitando o
 *     controle de fluxo (pausa/retomada) da impressora
 *   finalizar: fim do lattice (0xA6) -> velocidade 8 (0xBD) ->
 *     avanço de papel (0xA1) -> estado (0xA3)
 */
object CatProtocol {

    const val PRINTER_WIDTH = 384
    const val BYTES_PER_LINE = 48

    const val SERVICE_UUID_STR = "0000ae30-0000-1000-8000-00805f9a34fb"
    const val CHAR_DATA_UUID_STR = "0000ae01-0000-1000-8000-00805f9a34fb"
    const val CHAR_NOTIFY_UUID_STR = "0000ae02-0000-1000-8000-00805f9a34fb"

    const val CMD_RETRACT: Byte = 0xA0.toByte()
    const val CMD_FEED: Byte = 0xA1.toByte()
    const val CMD_DATA_LINE: Byte = 0xA2.toByte()
    const val CMD_GET_STATE: Byte = 0xA3.toByte()
    const val CMD_SET_DPI: Byte = 0xA4.toByte()
    const val CMD_LATTICE: Byte = 0xA6.toByte()
    const val CMD_GET_INFO: Byte = 0xA8.toByte()
    const val CMD_UPDATE_DEVICE: Byte = 0xA9.toByte()
    const val CMD_SET_ENERGY: Byte = 0xAF.toByte()
    const val CMD_SET_SPEED: Byte = 0xBD.toByte()
    const val CMD_APPLY_ENERGY: Byte = 0xBE.toByte()

    /** Sequências fixas de "lattice": enviar antes e depois dos dados de imagem. */
    val LATTICE_START = byteArrayOf(
        0x51, 0x78, 0xA6.toByte(), 0x00, 0x0B, 0x00,
        0xAA.toByte(), 0x55, 0x17, 0x38, 0x44, 0x5F, 0x5F, 0x5F,
        0x44, 0x38, 0x2C, 0xA1.toByte(), 0xFF.toByte()
    )
    val LATTICE_END = byteArrayOf(
        0x51, 0x78, 0xA6.toByte(), 0x00, 0x0B, 0x00,
        0xAA.toByte(), 0x55, 0x17, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x17, 0x11, 0xFF.toByte()
    )

    /** Sinal de pausa enviado pela impressora (controle de fluxo). */
    val FLOW_PAUSE = byteArrayOf(
        0x51, 0x78, 0xAE.toByte(), 0x01, 0x01, 0x00, 0x10, 0x70, 0xFF.toByte()
    )

    /** Sinal de retomada enviado pela impressora (controle de fluxo). */
    val FLOW_RESUME = byteArrayOf(
        0x51, 0x78, 0xAE.toByte(), 0x01, 0x01, 0x00, 0x00, 0x00, 0xFF.toByte()
    )

    /** CRC-8 (poli 0x07, init 0x00) sobre os bytes informados. */
    fun crc8(data: ByteArray): Byte {
        var crc = 0
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF
                else (crc shl 1) and 0xFF
            }
        }
        return crc.toByte()
    }

    /** Inverte a ordem dos bits de um byte (ex.: 0x01 -> 0x80). */
    fun mirrorByte(b: Byte): Byte {
        var v = b.toInt() and 0xFF
        v = ((v and 0x55) shl 1) or ((v ushr 1) and 0x55)
        v = ((v and 0x33) shl 2) or ((v ushr 2) and 0x33)
        v = ((v and 0x0F) shl 4) or ((v ushr 4) and 0x0F)
        return v.toByte()
    }

    /** Monta um pacote completo: 51 78 CMD 00 LEN_LO LEN_HI DATA CRC FF. */
    fun buildPacket(cmd: Byte, data: ByteArray): ByteArray {
        val out = ByteArray(8 + data.size)
        out[0] = 0x51
        out[1] = 0x78
        out[2] = cmd
        out[3] = 0
        out[4] = (data.size and 0xFF).toByte()
        out[5] = ((data.size shr 8) and 0xFF).toByte()
        data.copyInto(out, 6)
        out[6 + data.size] = crc8(data)
        out[7 + data.size] = 0xFF.toByte()
        return out
    }

    /** Consulta o estado da impressora (0xA3 com 1 byte de dados). */
    fun getStatePacket(): ByteArray = buildPacket(CMD_GET_STATE, byteArrayOf(0x00))

    /**
     * Inicia uma sessão de impressão (0xA3 com 1 byte de dados).
     * Nos modelos novos (como a MXW01), o pacote leva um prefixo 0x12.
     */
    fun startPrintingPacket(newKind: Boolean): ByteArray {
        val packet = buildPacket(CMD_GET_STATE, byteArrayOf(0x00))
        return if (newKind) byteArrayOf(0x12) + packet else packet
    }

    /** Define o DPI como 200 (comando 0xA4, dado 50). */
    fun setDpiPacket(): ByteArray = buildPacket(CMD_SET_DPI, byteArrayOf(50))

    /** Define a velocidade (comando 0xBD). Quanto menor, mais rápido. */
    fun setSpeedPacket(value: Int): ByteArray =
        buildPacket(CMD_SET_SPEED, byteArrayOf((value and 0xFF).toByte()))

    /** Define a energia térmica (comando 0xAF, 2 bytes little-endian, máx. 0xFFFF). */
    fun setEnergyPacket(amount: Int): ByteArray =
        buildPacket(CMD_SET_ENERGY, byteArrayOf((amount and 0xFF).toByte(), ((amount shr 8) and 0xFF).toByte()))

    /** Aplica a energia configurada (comando 0xBE, dado 0x01 = ligar). */
    fun applyEnergyPacket(): ByteArray = buildPacket(CMD_APPLY_ENERGY, byteArrayOf(0x01))

    /** Atualiza a configuração da impressora (comando 0xA9). */
    fun updateDevicePacket(): ByteArray = buildPacket(CMD_UPDATE_DEVICE, byteArrayOf(0x00))

    /** Consulta informações da impressora (comando 0xA8). */
    fun getInfoPacket(): ByteArray = buildPacket(CMD_GET_INFO, byteArrayOf(0x00))

    /** Avanço de papel (comando 0xA1, sempre com 2 bytes little-endian). */
    fun feedPacket(lines: Int): ByteArray =
        buildPacket(CMD_FEED, byteArrayOf((lines and 0xFF).toByte(), ((lines shr 8) and 0xFF).toByte()))

    /** Recuo de papel (comando 0xA0, sempre com 2 bytes little-endian). */
    fun retractPacket(lines: Int): ByteArray =
        buildPacket(CMD_RETRACT, byteArrayOf((lines and 0xFF).toByte(), ((lines shr 8) and 0xFF).toByte()))

    /** Rotaciona o bitmap em 0/90/180/270 graus. */
    fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        val d = ((degrees % 360) + 360) % 360
        if (d == 0) return src
        val matrix = Matrix()
        matrix.postRotate(d.toFloat())
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    /** Redimensiona mantendo a proporção para a largura da impressora (384 px). */
    fun scaleToWidth(src: Bitmap, width: Int = PRINTER_WIDTH): Bitmap {
        if (src.width == width) return src
        val height = (src.height * width.toFloat() / src.width).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, width, height, true)
    }

    /**
     * Converte um bitmap em linhas de impressão: dithering Floyd-Steinberg
     * para 1 bit, empacotamento MSB-first (8 pixels por byte) e inversão
     * dos bits de cada byte, como a impressora exige.
     * O bitmap de entrada deve ter 384 px de largura.
     */
    fun bitmapToScanlines(src: Bitmap): List<ByteArray> {
        val w = src.width
        val h = src.height
        val gray = FloatArray(w * h)
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            gray[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        val mono = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                val old = gray[idx]
                val newVal = if (old < 128f) 0f else 255f
                mono[idx] = newVal == 0f
                val err = old - newVal
                if (x + 1 < w) gray[idx + 1] += err * 7f / 16f
                if (y + 1 < h) {
                    if (x > 0) gray[idx + w - 1] += err * 3f / 16f
                    gray[idx + w] += err * 5f / 16f
                    if (x + 1 < w) gray[idx + w + 1] += err * 1f / 16f
                }
            }
        }
        val lines = ArrayList<ByteArray>(h)
        for (y in 0 until h) {
            val line = ByteArray(BYTES_PER_LINE)
            for (x in 0 until w) {
                if (mono[y * w + x]) {
                    line[x / 8] = (line[x / 8].toInt() or (0x80 shr (x % 8))).toByte()
                }
            }
            for (i in line.indices) line[i] = mirrorByte(line[i])
            lines.add(line)
        }
        return lines
    }

    /** Renderiza texto num bitmap branco de 384 px de largura (fonte do sistema). */
    fun renderTextToBitmap(text: String, textSizeSp: Float, density: Float): Bitmap {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.BLACK
        paint.textSize = textSizeSp * density
        val width = PRINTER_WIDTH
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width - 16)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.15f)
            .setIncludePad(true)
            .build()
        val bmp = Bitmap.createBitmap(width, layout.height + 16, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        canvas.save()
        canvas.translate(8f, 8f)
        layout.draw(canvas)
        canvas.restore()
        return bmp
    }

    /** Gera um QR Code centralizado num bitmap de 384x384 px. Retorna null se falhar. */
    fun qrToBitmap(content: String): Bitmap? {
        return try {
            val size = 352
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
            val bmp = Bitmap.createBitmap(PRINTER_WIDTH, PRINTER_WIDTH, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            val offX = (PRINTER_WIDTH - size) / 2
            val offY = (PRINTER_WIDTH - size) / 2
            for (y in 0 until size) {
                for (x in 0 until size) {
                    if (matrix[x, y]) bmp.setPixel(offX + x, offY + y, Color.BLACK)
                }
            }
            bmp
        } catch (e: Exception) {
            null
        }
    }
}
