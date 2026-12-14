package com.currensee.app.recognition

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import androidx.camera.core.ImageProxy
import androidx.core.graphics.scale
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Cara mengubah gambar persegi panjang menjadi 224x224. Harus sama dengan preprocessing TRAINING. */
enum class ResizeMode {
    /** Resize langsung, rasio ikut berubah (default image_dataset_from_directory / tf.image.resize). */
    SQUASH,
    /** Potong persegi di tengah lalu resize (perilaku lama aplikasi; crop_to_aspect_ratio=True). */
    CENTER_CROP
}

/** Satu kandidat orientasi. [extraRotation] = putaran searah jarum jam tambahan setelah crop. */
class OrientedInput(val extraRotation: Int, val input: ByteBuffer)

class PreparedInputs(
    val candidates: List<OrientedInput>,
    val cropBox: Rect?,          // dalam koordinat gambar tegak (sebelum margin dibuang), null = tidak dipotong
    val orientation: Orientation,
    val areaRatio: Float?,
    val mode: ResizeMode,
    /** Input khusus model koin: persegi di tengah gambar tegak. */
    val coinCandidates: List<OrientedInput> = emptyList(),
    val coinBox: Rect? = null
)

object ImagePreprocessor {
    const val SIZE = 224
    const val INPUT_BYTES = SIZE * SIZE * 3 * Float.SIZE_BYTES

    /** UBAH ini sesuai notebook training. Lihat catatan ResizeMode. */
    val RESIZE_MODE = ResizeMode.SQUASH
    private const val LOCATE_SIDE = 160
    private const val CROP_MARGIN = 0.04f
    /** Sisi crop koin relatif terhadap sisi pendek gambar. Tuning pada 0,3 - 0,5. */
    const val COIN_CROP_FRACTION = 0.4f
    private val COIN_ROTATIONS = listOf(0, 180)

    /** Jalur lama: tanpa auto-crop dan tanpa kandidat rotasi. Dipertahankan untuk kompatibilitas/test. */
    fun prepare(image: ImageProxy): ByteBuffer = withDecoded(image) { bitmap ->
        prepare(bitmap, Rect(image.cropRect), image.imageInfo.rotationDegrees)
    }

    /** Jalur baru: auto-crop + beberapa kandidat rotasi. */
    fun prepareCandidates(image: ImageProxy): PreparedInputs = withDecoded(image) { bitmap ->
        prepareCandidates(bitmap, Rect(image.cropRect), image.imageInfo.rotationDegrees)
    }

    private fun <T> withDecoded(image: ImageProxy, block: (Bitmap) -> T): T {
        val bitmap = when {
            image.format == ImageFormat.JPEG ||
                    (Build.VERSION.SDK_INT >= 34 && image.format == ImageFormat.JPEG_R) -> {
                require(image.planes.size == 1) { "Jumlah plane JPEG tidak sesuai" }
                val source = image.planes[0].buffer.duplicate().apply { rewind() }
                val bytes = ByteArray(source.remaining()).also { source.get(it) }
                // BitmapFactory membaca piksel mentah, tidak menerapkan rotasi EXIF.
                // JPEG_R didekode sebagai base image SDR, bukan nilai HDR/gainmap.
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                }) ?: error("JPEG tidak dapat didekode")
            }
            image.format == ImageFormat.YUV_420_888 || image.format == PixelFormat.RGBA_8888 ->
                image.toBitmap() // CameraX menangani rowStride/pixelStride; tanpa rotasi/crop.
            else -> error("Format ImageProxy tidak didukung: ${image.format}")
        }
        return try {
            require(bitmap.width == image.width && bitmap.height == image.height) {
                "Dimensi decode ${bitmap.width}x${bitmap.height} != ImageProxy ${image.width}x${image.height}"
            }
            block(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /** Tidak mengambil kepemilikan bitmap pemanggil. Rotasi searah jarum jam diterapkan sekali. */
    internal fun prepare(bitmap: Bitmap, crop: Rect, rotation: Int): ByteBuffer {
        val temporary = mutableSetOf<Bitmap>()
        try {
            val upright = upright(bitmap, crop, rotation, temporary)
            // Perilaku lama dipertahankan persis: center crop persegi lalu resize.
            return toInput(upright, ResizeMode.CENTER_CROP, temporary)
        } finally {
            temporary.forEach { if (it !== bitmap) it.recycle() }
        }
    }

    internal fun prepareCandidates(bitmap: Bitmap, crop: Rect, rotation: Int): PreparedInputs {
        val temporary = mutableSetOf<Bitmap>()
        try {
            val upright = upright(bitmap, crop, rotation, temporary)

            // 1. Cari uang pada thumbnail kecil (murah), lalu petakan ke resolusi penuh.
            val factor = LOCATE_SIDE.toFloat() / maxOf(upright.width, upright.height)
            val tw = maxOf(16, (upright.width * factor).toInt())
            val th = maxOf(16, (upright.height * factor).toInt())
            val thumb = upright.scale(tw, th, filter = true).also { temporary += it }
            val pixels = IntArray(tw * th).also { thumb.getPixels(it, 0, tw, 0, 0, tw, th) }
            val location = NoteLocator.locate(pixels, tw, th)
            CaptureDiagnostics.event {
                "LOCATOR found=${location != null} reason=${NoteLocator.lastReason} box=${location?.box} area=${location?.areaRatio} orient=${location?.orientation}"
            }

            var cropBox: Rect? = null
            var working = upright
            if (location != null) {
                val sx = upright.width.toFloat() / tw
                val sy = upright.height.toFloat() / th
                val mx = (location.box.width * sx * CROP_MARGIN).toInt()
                val my = (location.box.height * sy * CROP_MARGIN).toInt()
                val box = Rect(
                    (location.box.left * sx).toInt() - mx, (location.box.top * sy).toInt() - my,
                    (location.box.right * sx).toInt() + mx, (location.box.bottom * sy).toInt() + my
                )
                if (box.intersect(0, 0, upright.width, upright.height) &&
                    box.width() >= 32 && box.height() >= 32
                ) {
                    cropBox = box
                    working = Bitmap.createBitmap(upright, box.left, box.top, box.width(), box.height())
                        .also { temporary += it }
                }
            }
            CaptureDiagnostics.event { "CROP applied=${cropBox != null} cropBox=$cropBox" }

            // 2. Kandidat putaran tambahan. Sensor hanya tahu orientasi HP, bukan orientasi uang.
            val orientation = location?.orientation ?: Orientation.UNKNOWN
            val extras = when {
                location == null -> listOf(0, 180)             // tidak ada info: hanya tegak / terbalik
                orientation == Orientation.HORIZONTAL -> listOf(0, 180)
                orientation == Orientation.VERTICAL -> listOf(90, 270)
                else -> listOf(0, 180)
            }
            val candidates = extras.map { extra ->
                val oriented = if (extra == 0) working else
                    Bitmap.createBitmap(working, 0, 0, working.width, working.height,
                        Matrix().apply { postRotate(extra.toFloat()) }, true).also { temporary += it }
                OrientedInput(extra, toInput(oriented, RESIZE_MODE, temporary))
            }
            // 3. Jalur koin: selalu crop tengah, tidak bergantung pada locator.
            val side = (minOf(upright.width, upright.height) * COIN_CROP_FRACTION).toInt()
            val left = (upright.width - side) / 2
            val top = (upright.height - side) / 2
            val coinBox = Rect(left, top, left + side, top + side)
            val square = Bitmap.createBitmap(upright, left, top, side, side).also { temporary += it }
            val coinCandidates = COIN_ROTATIONS.map { extra ->
                val oriented = if (extra == 0) square else
                    Bitmap.createBitmap(square, 0, 0, side, side,
                        Matrix().apply { postRotate(extra.toFloat()) }, true).also { temporary += it }
                OrientedInput(extra, toInput(oriented, RESIZE_MODE, temporary))
            }
            CaptureDiagnostics.event { "COIN_CROP box=$coinBox fraction=$COIN_CROP_FRACTION" }
            return PreparedInputs(candidates, cropBox, orientation, location?.areaRatio, RESIZE_MODE,
                coinCandidates, coinBox)
        } finally {
            temporary.forEach { if (it !== bitmap) it.recycle() }
        }
    }

    private fun upright(bitmap: Bitmap, crop: Rect, rotation: Int, temporary: MutableSet<Bitmap>): Bitmap {
        require(rotation in listOf(0, 90, 180, 270)) { "Rotasi tidak didukung: $rotation" }
        require(!crop.isEmpty && Rect(0, 0, bitmap.width, bitmap.height).contains(crop)) {
            "cropRect di luar bitmap: $crop"
        }
        val cropped = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
            .also { temporary += it }
        return Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height,
            Matrix().apply { postRotate(rotation.toFloat()) }, true).also { temporary += it }
    }

    private fun toInput(source: Bitmap, mode: ResizeMode, temporary: MutableSet<Bitmap>): ByteBuffer {
        val resized = when (mode) {
            ResizeMode.SQUASH -> source.scale(SIZE, SIZE, filter = true)
            ResizeMode.CENTER_CROP -> {
                val side = minOf(source.width, source.height)
                // Potong bitmap sebelum resize: sampling bilinear tidak boleh mengambil piksel
                // dari luar center crop (drawBitmap dengan source Rect dapat mencampur tepinya).
                val square = Bitmap.createBitmap(source, (source.width - side) / 2,
                    (source.height - side) / 2, side, side).also { temporary += it }
                square.scale(SIZE, SIZE, filter = true)
            }
        }.also { temporary += it }
        val pixels = IntArray(SIZE * SIZE)
        resized.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        return ByteBuffer.allocateDirect(INPUT_BYTES).order(ByteOrder.nativeOrder()).apply {
            for (pixel in pixels) {
                // MobileNetV3 include_preprocessing=True: RGB FLOAT32 0..255, tanpa /255.
                putFloat(Color.red(pixel).toFloat())
                putFloat(Color.green(pixel).toFloat())
                putFloat(Color.blue(pixel).toFloat())
            }
            rewind()
        }
    }
}