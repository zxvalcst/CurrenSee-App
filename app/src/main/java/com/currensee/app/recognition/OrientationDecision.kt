package com.currensee.app.recognition

/** Hasil gabungan beberapa kandidat rotasi. [chosen] = indeks kandidat pemenang, null bila ditolak. */
data class OrientationOutcome(
    val result: RecognitionResult,
    val chosen: Int?,
    val perView: List<RecognitionResult>
)

/**
 * Menggabungkan keputusan per kandidat rotasi. RecognitionDecision.decide tetap pembuat keputusan
 * per kandidat (threshold tidak diubah); di sini hanya aturan lintas-kandidat:
 *  - tidak ada kandidat diterima                       -> Unrecognized
 *  - kandidat yang diterima beda nominal               -> Unrecognized (lebih baik "tidak yakin" daripada salah baca)
 *  - semua kandidat harus diterima dan sepakat         -> ambil yang skornya tertinggi
 *  - 1 diterima, 1 tidak                               -> dianggap Unrecognized
 */
object OrientationDecision {
    fun decide(views: List<Pair<ModelScores, ModelScores>>): OrientationOutcome {
        val perView = views.map { (paper, coin) -> RecognitionDecision.decide(paper, coin) }
        val accepted = perView.withIndex().filter { it.value is RecognitionResult.Recognized }
        // Semua kandidat rotasi harus diterima; satu saja menolak -> belum yakin.
        if (accepted.isEmpty() || accepted.size != perView.size) {
            val failure = perView.firstOrNull { it is RecognitionResult.Failure }
            return OrientationOutcome(failure ?: RecognitionResult.Unrecognized, null, perView)
        }
        val nominals = accepted.map { (it.value as RecognitionResult.Recognized).money }.distinct()
        if (nominals.size != 1) return OrientationOutcome(RecognitionResult.Unrecognized, null, perView)
        // Skor terendah dipakai agar riwayat mencatat keyakinan yang konservatif.
        val worst = accepted.minBy { (it.value as RecognitionResult.Recognized).score }
        return OrientationOutcome(worst.value, worst.index, perView)
    }
}
