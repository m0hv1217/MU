package com.example.visualrecorder.ai

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * kaldi 风格的 80 维 fbank，用来喂 3D-Speaker / CAM++。
 *
 * 与电脑端 `torchaudio.compliance.kaldi.fbank` 的参数保持一致：
 * 16 kHz、25 ms 窗（400 点）、10 ms 移（160 点）、预加重 0.97、hamming 窗、
 * 512 点 FFT、80 个 mel 滤波器（低频 20 Hz）、取自然对数、句级减均值（CMN）。
 * 只有参数对齐，手机和电脑算出的特征才能互相比较。
 */
object KaldiFbank {

    const val SAMPLE_RATE = 16000
    private const val FRAME_LEN = 400      // 25 ms
    private const val FRAME_SHIFT = 160    // 10 ms
    private const val FFT_SIZE = 512
    private const val NUM_MEL = 80
    private const val LOW_FREQ = 20.0
    private const val PREEMPH = 0.97f

    private val window = FloatArray(FRAME_LEN) { i ->
        (0.54 - 0.46 * kotlin.math.cos(2.0 * PI * i / (FRAME_LEN - 1))).toFloat()
    }
    private val melBank: Array<FloatArray> = buildMelBank()

    /** 返回 [帧数][80] 的特征；音频太短时返回空数组。 */
    fun compute(samples: ShortArray): Array<FloatArray> {
        if (samples.size < FRAME_LEN) return emptyArray()
        val float = FloatArray(samples.size) { samples[it].toFloat() / 32768f }

        // 预加重
        val emphasized = FloatArray(float.size)
        emphasized[0] = float[0]
        for (i in 1 until float.size) {
            emphasized[i] = float[i] - PREEMPH * float[i - 1]
        }

        val frames = (float.size - FRAME_LEN) / FRAME_SHIFT + 1
        if (frames <= 0) return emptyArray()
        val result = Array(frames) { FloatArray(NUM_MEL) }
        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        val power = FloatArray(FFT_SIZE / 2 + 1)

        for (f in 0 until frames) {
            val offset = f * FRAME_SHIFT
            java.util.Arrays.fill(re, 0f)
            java.util.Arrays.fill(im, 0f)
            for (i in 0 until FRAME_LEN) {
                // 去掉直流（kaldi 默认 remove_dc_offset=true：减去窗内均值）
                re[i] = emphasized[offset + i] * window[i]
            }
            var mean = 0f
            for (i in 0 until FRAME_LEN) mean += re[i]
            mean /= FRAME_LEN
            for (i in 0 until FRAME_LEN) re[i] -= mean

            fft(re, im)
            for (i in power.indices) power[i] = re[i] * re[i] + im[i] * im[i]

            for (m in 0 until NUM_MEL) {
                var sum = 0f
                val filters = melBank[m]
                for (i in power.indices) sum += filters[i] * power[i]
                result[f][m] = ln(max(sum, 1e-10f))
            }
        }

        // 句级减均值（CMN），和电脑端的 feats - feats.mean(dim=0) 对应
        for (m in 0 until NUM_MEL) {
            var sum = 0f
            for (f in 0 until frames) sum += result[f][m]
            val avg = sum / frames
            for (f in 0 until frames) result[f][m] -= avg
        }
        return result
    }

    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wReal = cos(angle).toFloat()
            val wImag = kotlin.math.sin(angle).toFloat()
            var i = 0
            while (i < n) {
                var curR = 1f
                var curI = 0f
                val half = len / 2
                for (k in 0 until half) {
                    val uR = re[i + k]
                    val uI = im[i + k]
                    val vR = re[i + k + half] * curR - im[i + k + half] * curI
                    val vI = re[i + k + half] * curI + im[i + k + half] * curR
                    re[i + k] = uR + vR
                    im[i + k] = uI + vI
                    re[i + k + half] = uR - vR
                    im[i + k + half] = uI - vI
                    val nextR = curR * wReal - curI * wImag
                    curI = curR * wImag + curI * wReal
                    curR = nextR
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** mel 三角滤波器组（与 kaldi 的 low_freq=20、high_freq=8000 对齐）。 */
    private fun buildMelBank(): Array<FloatArray> {
        val bins = FFT_SIZE / 2 + 1
        val fftBinWidth = SAMPLE_RATE.toDouble() / FFT_SIZE
        val melLow = mel(LOW_FREQ)
        val melHigh = mel(SAMPLE_RATE / 2.0)
        val points = DoubleArray(NUM_MEL + 2) { i ->
            melToHz(melLow + (melHigh - melLow) * i / (NUM_MEL + 1))
        }
        val bank = Array(NUM_MEL) { FloatArray(bins) }
        for (m in 1..NUM_MEL) {
            val left = points[m - 1]
            val center = points[m]
            val right = points[m + 1]
            for (k in 0 until bins) {
                val freq = k * fftBinWidth
                val weight = when {
                    freq <= left || freq >= right -> 0.0
                    freq <= center -> (freq - left) / (center - left)
                    else -> (right - freq) / (right - center)
                }
                bank[m - 1][k] = weight.toFloat()
            }
        }
        return bank
    }

    private fun mel(f: Double): Double = 1127.0 * ln(1.0 + f / 700.0)
    private fun melToHz(m: Double): Double = 700.0 * (kotlin.math.exp(m / 1127.0) - 1.0)


    /**
     * 最响那一段的响度（dBFS）：按 50 ms 分窗取窗内 RMS，取最响的窗。
     *
     * 为什么不用整段平均：录像里常常大段是安静、只有 1~2 秒有人说话，
     * 整段平均会被静音拉低到"看起来很安静"，于是错误地跳过声纹。
     */
    fun loudnessPeakDb(samples: ShortArray, window: Int = 800): Double {
        if (samples.isEmpty()) return -120.0
        var peak = 0.0
        var index = 0
        while (index + window <= samples.size) {
            var sum = 0.0
            for (i in index until index + window) sum += samples[i].toDouble() * samples[i]
            val rms = sqrt(sum / window) / 32768.0
            if (rms > peak) peak = rms
            index += window
        }
        if (index < samples.size) {
            var sum = 0.0
            var count = 0
            for (i in index until samples.size) {
                sum += samples[i].toDouble() * samples[i]
                count++
            }
            val rms = if (count > 0) sqrt(sum / count) / 32768.0 else 0.0
            if (rms > peak) peak = rms
        }
        return if (peak <= 0.0) -120.0 else 20.0 * log10(peak)
    }

    /** 简单的 10*log10 能量，调试用。 */
    fun loudnessDb(samples: ShortArray): Double {
        if (samples.isEmpty()) return -120.0
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s
        val rms = sqrt(sum / samples.size) / 32768.0
        return if (rms <= 0.0) -120.0 else 20.0 * log10(rms)
    }
}
