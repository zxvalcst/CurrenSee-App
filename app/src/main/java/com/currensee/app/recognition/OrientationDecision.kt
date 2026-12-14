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
    /**
     * Kertas diputuskan dari [views] (jalur lama). Koin diputuskan dari [coinViews] (crop tengah),
     * dan hanya diterima bila model kertas pada SEMUA view lama menyatakan bukan uang.
     * [OrientationOutcome.chosen] null untuk hasil koin; perView selalu milik jalur lama.
     */
    fun decide(
        views: List<Pair<ModelScores, ModelScores>>,
        coinViews: List<ModelScores>
    ): OrientationOutcome {
        val old = decide(views)
        if (coinViews.isEmpty()) return old
        val oldResult = old.result
        if (oldResult is RecognitionResult.Failure ||
            (oldResult is RecognitionResult.Recognized && oldResult.money.kind == MoneyKind.PAPER)
        ) return old

        val pairs = views.flatMap { (paper, _) -> coinViews.map { paper to it } }
        val result = decide(pairs).result
        val accepted = result is RecognitionResult.Recognized && result.money.kind == MoneyKind.COIN
        return OrientationOutcome(
            if (accepted) result else RecognitionResult.Unrecognized, null, old.perView
        )
    }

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