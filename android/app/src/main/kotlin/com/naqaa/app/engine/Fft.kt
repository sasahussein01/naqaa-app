package com.naqaa.app.engine

import kotlin.math.cos
import kotlin.math.sin

/**
 * FFT سريعة مختلطة العوامل (mixed-radix Cooley–Tukey, decimation-in-time)
 * لأحجام محرك «نقاء»: أي حجم على صورة 2^a·3^b·5^c، ومنها فعليًا:
 * 4096/8192 (radix-2، البوابة)، 6144 = 3×2048 (9703)،
 * 5120 = 5×1024 (Inst_HQ_4)، 7680 = 3×5×512 (Voc_FT).
 *
 * - تعمل in-place على مصفوفتي re/im منفصلتين.
 * - كل الجداول والمخازن المؤقتة (ومنها تحويلات فرعية) تُخصَّص مرة
 *   واحدة في المنشئ؛ لا تخصيصات داخل حلقات التحويل.
 * - ليست آمنة للخيوط: نسخة واحدة لكل خيط.
 *
 * التعريف: forward هو DFT القياسي بإشارة سالبة
 *   X[k] = Σ x[n]·exp(-2πi·k·n/N)
 * وinverse مقسوم على N، فيكون inverse(forward(x)) = x.
 *
 * خوارزمية العامل الصغير r (3 أو 5) مع N = r·M:
 *   A_s = DFT_M(x[s::r])، s = 0..r-1
 *   X[k + j·M] = Σ_s ω_r^(j·s) · W_N^(s·k) · A_s[k]
 * حيث k = 0..M-1، j = 0..r-1، W_N = exp(-2πi/N)، ω_r = exp(-2πi/r).
 */
class Fft(val size: Int) {

    private val isPow2: Boolean = size > 0 && (size and (size - 1)) == 0

    // عامل صغير 3 أو 5 لحالة غير قوة-2؛ subSize = size / factor
    private val factor: Int
    private val subSize: Int
    private val sub: Fft? // تحويل فرعي بحجم subSize (قد يكون هو نفسه مختلطًا)

    // جداول radix-2 (عندما يكون size قوة 2): عكس البتات وtwiddles
    private val rev: IntArray?
    private val twRe: FloatArray?
    private val twIm: FloatArray?

    // حالة العامل الصغير: مخزن مؤقت r تحويلات subSize متجاورة،
    // وعوامل W_N^(s·k) لـs=1..r-1 (k=0..subSize-1) في مصفوفتين
    // مفهرستين [(s-1)*subSize + k]، وجذور ω_r^j لـj=0..r-1.
    private val scratchRe: FloatArray?
    private val scratchIm: FloatArray?
    private val mixRe: FloatArray?
    private val mixIm: FloatArray?
    private val rootRe: FloatArray?
    private val rootIm: FloatArray?

    init {
        require(size >= 1) { "Fft: حجم غير صالح: $size" }
        // تحقق أن الحجم 2^a·3^b·5^c فقط
        var rest = size
        while (rest % 2 == 0) rest /= 2
        while (rest % 3 == 0) rest /= 3
        while (rest % 5 == 0) rest /= 5
        require(rest == 1) { "Fft يدعم فقط أحجام 2^a·3^b·5^c، وصل: $size" }

        if (isPow2) {
            factor = 2
            subSize = size
            sub = null
            val bits = Integer.numberOfTrailingZeros(size)
            rev = IntArray(size)
            for (i in 0 until size) {
                rev[i] = if (bits == 0) 0 else Integer.reverse(i) ushr (32 - bits)
            }
            twRe = FloatArray(size / 2)
            twIm = FloatArray(size / 2)
            for (k in 0 until size / 2) {
                val a = -2.0 * Math.PI * k / size
                twRe[k] = cos(a).toFloat()
                twIm[k] = sin(a).toFloat()
            }
            scratchRe = null; scratchIm = null
            mixRe = null; mixIm = null; rootRe = null; rootIm = null
        } else {
            // عامل 3 أولًا إن وُجد (7680 = 3×2560)، وإلا 5 (5120 = 5×1024)
            factor = if (size % 3 == 0) 3 else 5
            subSize = size / factor
            sub = Fft(subSize)
            rev = null; twRe = null; twIm = null
            scratchRe = FloatArray(size)
            scratchIm = FloatArray(size)
            mixRe = FloatArray((factor - 1) * subSize)
            mixIm = FloatArray((factor - 1) * subSize)
            for (s in 1 until factor) {
                for (k in 0 until subSize) {
                    val a = -2.0 * Math.PI * s * k / size
                    mixRe[(s - 1) * subSize + k] = cos(a).toFloat()
                    mixIm[(s - 1) * subSize + k] = sin(a).toFloat()
                }
            }
            rootRe = FloatArray(factor)
            rootIm = FloatArray(factor)
            for (j in 0 until factor) {
                val a = -2.0 * Math.PI * j / factor
                rootRe[j] = cos(a).toFloat()
                rootIm[j] = sin(a).toFloat()
            }
        }
    }

    /** تحويل أمامي in-place. re/im طولهما >= offset+size. */
    fun forward(re: FloatArray, im: FloatArray, offset: Int = 0) {
        if (isPow2) {
            radix2(re, im, offset)
        } else {
            forwardMixed(re, im, offset)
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

    /** radix-2 تكراري in-place على مقطع [offset, offset+size). */
    private fun radix2(re: FloatArray, im: FloatArray, offset: Int) {
        val n = size
        if (n <= 1) return
        val rv = rev!!
        val twr = twRe!!
        val twi = twIm!!
        // تبديل عكس البتات
        for (i in 0 until n) {
            val j = rv[i]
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
                    val wr = twr[tw]; val wi = twi[tw]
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
     * حالة العامل الصغير r ∈ {3,5}، N = r·M:
     * r تحويلات M للمتتابعات x[s::r] في المخزن المؤقت، ثم الدمج
     *   X[k + j·M] = Σ_s ω_r^(j·s) · (W_N^(s·k) · A_s[k])
     * بضرب twiddle أولًا في مكانه داخل المخزن (s>=1)، ثم DFT صغيرة
     * بطول r لكل k (r=3 أو 5: ضربات مباشرة من جدول الجذور).
     */
    private fun forwardMixed(re: FloatArray, im: FloatArray, offset: Int) {
        val r = factor
        val m = subSize
        val sr = scratchRe!!
        val si = scratchIm!!
        val subFft = sub!!
        for (s in 0 until r) {
            val dst = s * m
            var src = offset + s
            for (i in 0 until m) {
                sr[dst + i] = re[src]
                si[dst + i] = im[src]
                src += r
            }
            subFft.forward(sr, si, dst)
        }
        // B_s[k] = W_N^(s·k)·A_s[k] في المكان نفسه (s=0 بلا عامل)
        val mr = mixRe!!
        val mi = mixIm!!
        for (s in 1 until r) {
            val base = s * m
            val twBase = (s - 1) * m
            for (k in 0 until m) {
                val wr = mr[twBase + k]
                val wi = mi[twBase + k]
                val xr = sr[base + k]
                val xi = si[base + k]
                sr[base + k] = xr * wr - xi * wi
                si[base + k] = xr * wi + xi * wr
            }
        }
        // DFT بطول r لكل k: X[k+jM] = Σ_s (ω^j)^s · B_s[k]
        val rr = rootRe!!
        val ri = rootIm!!
        for (k in 0 until m) {
            for (j in 0 until r) {
                var sumRe = sr[k] // s=0: العامل 1
                var sumIm = si[k]
                for (s in 1 until r) {
                    val rootIdx = (j * s) % r
                    val wr = rr[rootIdx]
                    val wi = ri[rootIdx]
                    val xr = sr[s * m + k]
                    val xi = si[s * m + k]
                    sumRe += xr * wr - xi * wi
                    sumIm += xr * wi + xi * wr
                }
                re[offset + k + j * m] = sumRe
                im[offset + k + j * m] = sumIm
            }
        }
    }
}
