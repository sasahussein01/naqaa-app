package com.naqaa.app.engine

import kotlin.math.cos
import kotlin.math.sin

/**
 * FFT سريعة مخصصة لأحجام محرك «نقاء»: 4096 و8192 (radix-2)
 * و6144 = 3 × 2048 (radix-2 + عامل 3 بطريقة Cooley–Tukey).
 *
 * - تعمل in-place على مصفوفتي re/im منفصلتين.
 * - كل الجداول والمخازن المؤقتة تُخصَّص مرة واحدة في المنشئ؛
 *   لا تخصيصات داخل حلقات التحويل.
 * - ليست آمنة للخيوط: نسخة واحدة لكل خيط.
 *
 * التعريف: forward هو DFT القياسي بإشارة سالبة
 *   X[k] = Σ x[n]·exp(-2πi·k·n/N)
 * وinverse مقسوم على N، فيكون inverse(forward(x)) = x.
 */
class Fft(val size: Int) {

    private val isPow2: Boolean = size > 0 && (size and (size - 1)) == 0
    private val subSize: Int // حجم radix-2 الداخلي: size نفسه أو size/3
    private val rev: IntArray // تبديل عكس البتات لحجم subSize
    private val twRe: FloatArray // exp(-2πi·k/subSize)، k = 0..subSize/2-1
    private val twIm: FloatArray

    // مخزن مؤقت لحالة العامل 3 فقط (6144): ثلاث تحويلات 2048 متجاورة.
    private val scratchRe: FloatArray?
    private val scratchIm: FloatArray?

    // عوامل الدمج لحالة العامل 3: exp(-2πi·k/size) وexp(-4πi·k/size)
    private val mixRe: FloatArray?
    private val mixIm: FloatArray?
    private val mix2Re: FloatArray?
    private val mix2Im: FloatArray?

    init {
        require(size == 4096 || size == 6144 || size == 8192) {
            "Fft يدعم فقط 4096/6144/8192، وصل: $size"
        }
        subSize = if (isPow2) size else size / 3
        val bits = Integer.numberOfTrailingZeros(subSize)
        rev = IntArray(subSize)
        for (i in 0 until subSize) {
            rev[i] = Integer.reverse(i) ushr (32 - bits)
        }
        twRe = FloatArray(subSize / 2)
        twIm = FloatArray(subSize / 2)
        for (k in 0 until subSize / 2) {
            val a = -2.0 * Math.PI * k / subSize
            twRe[k] = cos(a).toFloat()
            twIm[k] = sin(a).toFloat()
        }
        if (isPow2) {
            scratchRe = null; scratchIm = null
            mixRe = null; mixIm = null; mix2Re = null; mix2Im = null
        } else {
            scratchRe = FloatArray(size)
            scratchIm = FloatArray(size)
            mixRe = FloatArray(subSize); mixIm = FloatArray(subSize)
            mix2Re = FloatArray(subSize); mix2Im = FloatArray(subSize)
            for (k in 0 until subSize) {
                val a = -2.0 * Math.PI * k / size
                mixRe[k] = cos(a).toFloat(); mixIm[k] = sin(a).toFloat()
                mix2Re[k] = cos(2 * a).toFloat(); mix2Im[k] = sin(2 * a).toFloat()
            }
        }
    }

    /** تحويل أمامي in-place. re/im طولهما >= offset+size. */
    fun forward(re: FloatArray, im: FloatArray, offset: Int = 0) {
        if (isPow2) {
            radix2(re, im, offset)
        } else {
            forward3(re, im, offset)
        }
    }

    /** تحويل عكسي in-place مقسوم على size. */
    fun inverse(re: FloatArray, im: FloatArray, offset: Int = 0) {
        // inverse(x) = conj(forward(conj(x))) / N
        for (i in offset until offset + size) im[i] = -im[i]
        forward(re, im, offset)
        val inv = 1f / size
        for (i in offset until offset + size) {
            re[i] *= inv
            im[i] = -im[i] * inv
        }
    }

    /**
     * تحويل أمامي لبيانات interleaved ‏[re0,im0,re1,im1,...] in-place.
     * يستخدم مخزنًا مؤقتًا داخليًا (يُخصَّص عند أول استدعاء فقط).
     */
    fun forwardInterleaved(data: FloatArray, offset: Int = 0) {
        val (sr, si) = interleavedScratch()
        for (i in 0 until size) {
            sr[i] = data[offset + 2 * i]
            si[i] = data[offset + 2 * i + 1]
        }
        forward(sr, si, 0)
        for (i in 0 until size) {
            data[offset + 2 * i] = sr[i]
            data[offset + 2 * i + 1] = si[i]
        }
    }

    /** تحويل عكسي لبيانات interleaved in-place مقسوم على size. */
    fun inverseInterleaved(data: FloatArray, offset: Int = 0) {
        val (sr, si) = interleavedScratch()
        for (i in 0 until size) {
            sr[i] = data[offset + 2 * i]
            si[i] = data[offset + 2 * i + 1]
        }
        inverse(sr, si, 0)
        for (i in 0 until size) {
            data[offset + 2 * i] = sr[i]
            data[offset + 2 * i + 1] = si[i]
        }
    }

    private var ilRe: FloatArray? = null
    private var ilIm: FloatArray? = null
    private fun interleavedScratch(): Pair<FloatArray, FloatArray> {
        var r = ilRe; var i = ilIm
        if (r == null || i == null) {
            r = FloatArray(size); i = FloatArray(size)
            ilRe = r; ilIm = i
        }
        return r to i
    }

    /** radix-2 تكراري in-place على مقطع [offset, offset+subSize). */
    private fun radix2(re: FloatArray, im: FloatArray, offset: Int) {
        val n = subSize
        // تبديل عكس البتات
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                val a = offset + i; val b = offset + j
                var t = re[a]; re[a] = re[b]; re[b] = t
                t = im[a]; im[a] = im[b]; im[b] = t
            }
        }
        var len = 2
        while (len <= n) {
            val half = len / 2
            val step = n / len // مؤشر جدول twiddle لكل خطوة
            var base = 0
            while (base < n) {
                var tw = 0
                for (k in 0 until half) {
                    val wr = twRe[tw]; val wi = twIm[tw]
                    val a = offset + base + k
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    tw += step
                }
                base += len
            }
            len = len shl 1
        }
    }

    /**
     * حالة 6144 = 3×2048 (decimation-in-time):
     * ثلاث تحويلات 2048 للمتتابعات x[0::3] وx[1::3] وx[2::3]، ثم
     *   X[k]        = A[k] + W^k·B[k] + W^{2k}·C[k]
     *   X[k+2048]   = A[k] + ω·W^k·B[k] + ω²·W^{2k}·C[k]
     *   X[k+4096]   = A[k] + ω²·W^k·B[k] + ω·W^{2k}·C[k]
     * حيث W = exp(-2πi/6144)، ω = exp(-2πi/3) = -1/2 - i·√3/2.
     */
    private fun forward3(re: FloatArray, im: FloatArray, offset: Int) {
        val m = subSize
        val sr = scratchRe!!; val si = scratchIm!!
        for (s in 0 until 3) {
            val dst = s * m
            var src = offset + s
            for (i in 0 until m) {
                sr[dst + i] = re[src]
                si[dst + i] = im[src]
                src += 3
            }
            radix2(sr, si, dst)
        }
        val mr = mixRe!!; val mi = mixIm!!
        val m2r = mix2Re!!; val m2i = mix2Im!!
        val wRe = -0.5f
        val wIm = -0.8660254f // -√3/2
        for (k in 0 until m) {
            val ar = sr[k]; val ai = si[k]
            // b = W^k · B[k]
            val br0 = sr[m + k]; val bi0 = si[m + k]
            val br = br0 * mr[k] - bi0 * mi[k]
            val bi = br0 * mi[k] + bi0 * mr[k]
            // c = W^{2k} · C[k]
            val cr0 = sr[2 * m + k]; val ci0 = si[2 * m + k]
            val cr = cr0 * m2r[k] - ci0 * m2i[k]
            val ci = cr0 * m2i[k] + ci0 * m2r[k]

            re[offset + k] = ar + br + cr
            im[offset + k] = ai + bi + ci

            // ω·b وω²·c حيث ω² = conj(ω)
            val wbr = br * wRe - bi * wIm
            val wbi = br * wIm + bi * wRe
            val wcr = cr * wRe + ci * wIm // ω²·c: (wRe - i·wIm)(cr + i·ci) لأن wIm سالب
            val wci = -cr * wIm + ci * wRe
            // تحقق: ω² = -1/2 + i·√3/2 = wRe - i·wIm (لأن wIm = -√3/2)
            re[offset + k + m] = ar + wbr + wcr
            im[offset + k + m] = ai + wbi + wci

            // ω²·b وω·c
            val w2br = br * wRe + bi * wIm
            val w2bi = -br * wIm + bi * wRe
            val w2cr = cr * wRe - ci * wIm
            val w2ci = cr * wIm + ci * wRe
            re[offset + k + 2 * m] = ar + w2br + w2cr
            im[offset + k + 2 * m] = ai + w2bi + w2ci
        }
    }
}
