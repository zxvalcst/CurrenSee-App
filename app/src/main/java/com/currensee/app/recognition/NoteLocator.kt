package com.currensee.app.recognition

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Murni Kotlin (tanpa android.*) supaya bisa diuji di JVM.
 * Menerima thumbnail kecil (disarankan sisi terpanjang ~160 px), mengembalikan koordinat
 * dalam thumbnail yang sama. Pemanggil yang memetakan kembali ke resolusi penuh.
 */
data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

/** Arah sumbu panjang objek, dilihat dari gambar yang sudah tegak menurut sensor/layar. */
enum class Orientation { HORIZONTAL, VERTICAL, UNKNOWN }

data class NoteLocation(val box: PixelRect, val orientation: Orientation, val areaRatio: Float)

/**
 * Mencari objek terbesar di atas latar polos. Sengaja konservatif: bila latar tidak polos,
 * objek menyentuh tepi, atau tidak ada yang bisa dipotong, hasilnya null dan pemanggil memakai
 * seluruh frame (perilaku lama). Tidak pernah menebak.
 */
object NoteLocator {
    @Volatile var lastReason: String = "ok"
    private const val BORDER_FRACTION = 0.05f      // tebal cincin tepi untuk menaksir latar
    private const val MIN_BORDER_HOMOGENEOUS = 0.75f
    private const val BORDER_TOLERANCE = 60        // jarak L1 RGB (0..765) yang dianggap "latar"
    private const val MIN_THRESHOLD = 45
    private const val MIN_AREA = 0.06f
    private const val MAX_AREA = 0.92f
    private const val NO_CROP_COVERAGE = 0.95f
    private const val ELONGATION_MIN = 1.35f       // rasio sumbu panjang/pendek agar dianggap persegi panjang
    private const val AXIS_AMBIGUOUS_DEG = 15.0    // sumbu terlalu miring (dekat 45 derajat) -> UNKNOWN

    fun locate(argb: IntArray, width: Int, height: Int): NoteLocation? {
        require(width > 0 && height > 0 && argb.size == width * height)
        lastReason = "ok"
        if (width < 16 || height < 16) {
            lastReason = "thumbnail_terlalu_kecil ${width}x$height"
            return null
        }

        // 1. Warna latar = median cincin tepi.
        val t = max(2, (min(width, height) * BORDER_FRACTION).toInt())
        val border = ArrayList<Int>()
        for (y in 0 until height) for (x in 0 until width) {
            if (x < t || x >= width - t || y < t || y >= height - t) border += argb[y * width + x]
        }
        val bgR = median(border.map { (it shr 16) and 0xFF })
        val bgG = median(border.map { (it shr 8) and 0xFF })
        val bgB = median(border.map { it and 0xFF })
        fun dist(p: Int) = abs(((p shr 16) and 0xFF) - bgR) + abs(((p shr 8) and 0xFF) - bgG) + abs((p and 0xFF) - bgB)

        // 2. Latar harus polos; kalau tidak (uang memenuhi tepi, meja bermotif) jangan memotong.
        val borderDist = border.map { dist(it) }.sorted()
        val homogeneous = borderDist.count { it <= BORDER_TOLERANCE }.toFloat() / borderDist.size
        // setelah menghitung homogeneous
        if (homogeneous < MIN_BORDER_HOMOGENEOUS) {
            lastReason = "latar_tidak_polos homogeneous=$homogeneous"
            return null
        }
        val p90 = borderDist[(borderDist.size * 0.9f).toInt().coerceAtMost(borderDist.size - 1)]
        val threshold = max(MIN_THRESHOLD, 3 * p90)

        // 3. Mask latar-depan, ditebalkan 2 piksel agar bagian dalam uang yang pucat tidak memecah objek.
        val raw = BooleanArray(width * height) { dist(argb[it]) > threshold }
        val mask = dilate(raw, width, height, 2)

        // 4. Komponen terhubung terbesar (4-tetangga).
        val component = largestComponent(mask, width, height)
        if (component == null) {
            lastReason = "tidak_ada_objek"
            return null
        }
        var count = 0
        var minX = width; var minY = height; var maxX = -1; var maxY = -1
        var sx = 0.0; var sy = 0.0
        for (i in component) if (raw[i]) {
            val x = i % width; val y = i / width
            count++; sx += x; sy += y
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
        }
        if (count == 0) {
            lastReason = "objek_kosong"
            return null
        }
        val area = count.toFloat() / (width * height)
        // setelah menghitung area
        if (area < MIN_AREA || area > MAX_AREA) {
            lastReason = "luas_di_luar_batas area=$area"
            return null
        }
        val box = PixelRect(minX, minY, maxX + 1, maxY + 1)
        if (box.width >= NO_CROP_COVERAGE * width && box.height >= NO_CROP_COVERAGE * height) {
            lastReason = "objek_memenuhi_frame"
            return null
        }

        // 5. Momen kedua -> arah sumbu panjang.
        val mx = sx / count; val my = sy / count
        var mu20 = 0.0; var mu02 = 0.0; var mu11 = 0.0
        for (i in component) if (raw[i]) {
            val dx = i % width - mx; val dy = i / width - my
            mu20 += dx * dx; mu02 += dy * dy; mu11 += dx * dy
        }
        mu20 /= count; mu02 /= count; mu11 /= count
        val common = sqrt(((mu20 - mu02) / 2).let { it * it } + mu11 * mu11)
        val l1 = (mu20 + mu02) / 2 + common
        val l2 = (mu20 + mu02) / 2 - common
        val elongation = if (l2 <= 1e-9) Double.MAX_VALUE else sqrt(l1 / l2)
        val orientation = if (elongation < ELONGATION_MIN) {
            Orientation.UNKNOWN
        } else {
            val angle = Math.toDegrees(0.5 * atan2(2 * mu11, mu20 - mu02)) // -90..90, 0 = horizontal
            val a = abs(angle)
            when {
                abs(a - 45.0) < AXIS_AMBIGUOUS_DEG -> Orientation.UNKNOWN
                a < 45.0 -> Orientation.HORIZONTAL
                else -> Orientation.VERTICAL
            }
        }
        return NoteLocation(box, orientation, area)
    }

    private fun median(values: List<Int>): Int = values.sorted()[values.size / 2]

    private fun dilate(src: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val horizontal = BooleanArray(w * h)
        for (y in 0 until h) {
            var last = -1000
            // jarak ke True terakhir di kiri, lalu cek kanan lewat pass kedua
            for (x in 0 until w) { if (src[y * w + x]) last = x; if (x - last <= r) horizontal[y * w + x] = true }
            last = 1_000_000
            for (x in w - 1 downTo 0) { if (src[y * w + x]) last = x; if (last - x <= r) horizontal[y * w + x] = true }
        }
        val out = BooleanArray(w * h)
        for (x in 0 until w) {
            var last = -1000
            for (y in 0 until h) { if (horizontal[y * w + x]) last = y; if (y - last <= r) out[y * w + x] = true }
            last = 1_000_000
            for (y in h - 1 downTo 0) { if (horizontal[y * w + x]) last = y; if (last - y <= r) out[y * w + x] = true }
        }
        return out
    }

    private fun largestComponent(mask: BooleanArray, w: Int, h: Int): IntArray? {
        val seen = BooleanArray(w * h)
        var best: IntArray? = null
        val stack = IntArray(w * h)
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var sp = 0; var n = 0
            stack[sp++] = start; seen[start] = true
            val members = ArrayList<Int>()
            while (sp > 0) {
                val i = stack[--sp]; members += i; n++
                val x = i % w; val y = i / w
                if (x > 0 && mask[i - 1] && !seen[i - 1]) { seen[i - 1] = true; stack[sp++] = i - 1 }
                if (x < w - 1 && mask[i + 1] && !seen[i + 1]) { seen[i + 1] = true; stack[sp++] = i + 1 }
                if (y > 0 && mask[i - w] && !seen[i - w]) { seen[i - w] = true; stack[sp++] = i - w }
                if (y < h - 1 && mask[i + w] && !seen[i + w]) { seen[i + w] = true; stack[sp++] = i + w }
            }
            if (best == null || n > best.size) best = members.toIntArray()
        }
        return best
    }
}