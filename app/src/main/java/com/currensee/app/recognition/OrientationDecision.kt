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
 *  - tidak ada kandidat diterima        -> Unrecognized
 *  - kandidat yang diterima beda nominal -> Unrecognized (lebih baik "tidak yakin" daripada salah baca)
 *  - semua yang diterima sepakat         -> ambil yang skornya tertinggi
 */
object OrientationDecision {
    fun decide(views: List<Pair<ModelScores, ModelScores>>): OrientationOutcome {
        val perView = views.map { (paper, coin) -> RecognitionDecision.decide(paper, coin) }
        val accepted = perView.withIndex().filter { it.value is RecognitionResult.Recognized }
        if (accepted.isEmpty()) {
            val failure = perView.firstOrNull { it is RecognitionResult.Failure }
            return OrientationOutcome(failure ?: RecognitionResult.Unrecognized, null, perView)
        }
        val nominals = accepted.map { (it.value as RecognitionResult.Recognized).money }.distinct()
        if (nominals.size != 1) return OrientationOutcome(RecognitionResult.Unrecognized, null, perView)
        val best = accepted.maxBy { (it.value as RecognitionResult.Recognized).score }
        return OrientationOutcome(best.value, best.index, perView)
    }
}
