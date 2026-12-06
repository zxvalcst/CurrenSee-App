package com.currensee.app.debug

import android.content.Context
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.currensee.app.recognition.Denomination
import com.currensee.app.recognition.RecognitionResult
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DebugMeta {
    @Volatile var truth = ""        // mis. logam_1000, kertas_20000, bukan_uang
    @Volatile var side = ""         // depan / belakang
    @Volatile var background = ""   // polos / meja / motif / tangan
    @Volatile var lighting = ""     // terang / redup / bayangan
    @Volatile var distance = ""     // dekat / sedang / jauh
}

object DebugLogger {
    private const val HEADER =
        "id,benar,sisi,latar,cahaya,jarak,status,prediksi,verdict,skor,rotasi,foto"

    @Synchronized
    fun record(context: Context, image: ImageProxy, result: RecognitionResult) {
        try {
            val dir = context.getExternalFilesDir("debug") ?: return
            val id = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            val photo = "$id.jpg"
            val buf = image.planes[0].buffer.duplicate().apply { rewind() } // JPEG; jangan ubah posisi aslinya
            File(dir, photo).writeBytes(ByteArray(buf.remaining()).also { buf.get(it) })

            val (status, predicted, score) = when (result) {
                is RecognitionResult.Recognized -> Triple("RECOGNIZED", result.money.label, result.score.toString())
                is RecognitionResult.Unrecognized -> Triple("UNRECOGNIZED", "", "")
                is RecognitionResult.Failure -> Triple("FAILURE", "", "")
            }
            val m = DebugMeta
            val verdict = when {
                status != "RECOGNIZED" -> "TIDAK_TERDETEKSI"
                m.truth.isBlank() -> ""
                predicted == m.truth -> "BENAR"
                else -> "SALAH"
            }
            val csv = File(dir, "hasil_uji.csv")
            if (!csv.exists()) csv.appendText(HEADER + "\n")
            csv.appendText(listOf(id, m.truth, m.side, m.background, m.lighting, m.distance,
                status, predicted, verdict, score, image.imageInfo.rotationDegrees, photo)
                .joinToString(",") + "\n")
        } catch (e: Exception) {
            Log.w("DebugLogger", "Gagal menyimpan data uji", e)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChipRow(title: String, options: List<String>, selected: String, onSelect: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, color = Color.White, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
        options.forEach { o ->
            FilterChip(selected = o == selected, onClick = { onSelect(o) },
                label = { Text(o, fontSize = 11.sp) })
        }
    }
}

@Composable
fun DebugPanel(modifier: Modifier = Modifier) {
    var truth by remember { mutableStateOf(DebugMeta.truth) }
    var side by remember { mutableStateOf(DebugMeta.side) }
    var bg by remember { mutableStateOf(DebugMeta.background) }
    var light by remember { mutableStateOf(DebugMeta.lighting) }
    var dist by remember { mutableStateOf(DebugMeta.distance) }
    Column(modifier.background(Color(0xCC000000)).padding(6.dp)) {
        ChipRow("Uang", Denomination.entries.map { it.label } + "bukan_uang", truth) { truth = it; DebugMeta.truth = it }
        ChipRow("Sisi", listOf("depan", "belakang"), side) { side = it; DebugMeta.side = it }
        ChipRow("Latar", listOf("polos", "meja", "motif", "tangan"), bg) { bg = it; DebugMeta.background = it }
        ChipRow("Cahaya", listOf("terang", "redup", "bayangan"), light) { light = it; DebugMeta.lighting = it }
        ChipRow("Jarak", listOf("dekat", "sedang", "jauh"), dist) { dist = it; DebugMeta.distance = it }
    }
}