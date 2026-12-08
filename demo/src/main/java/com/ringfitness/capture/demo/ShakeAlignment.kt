package com.ringfitness.capture.demo

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InterruptedIOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** Uses the phone clock only to bound the search. Button presses are never clock anchors. */
internal object ShakeAlignment {
    private const val STEP = 5_000_000L
    private const val SECOND = 1_000_000_000L
    private const val QUIET = 40 // 200 ms of quiet on each side of the active waveform
    private const val MIN_CORRELATION = 0.72
    private const val MIN_MARGIN = 0.085
    private const val COMPARABLE_ENERGY = 0.40

    class PairingFailure(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

    private inline fun requireMatch(condition: Boolean, message: () -> String) {
        if (!condition) throw PairingFailure(message())
    }

    data class Anchor(val ringNs: Long, val polarNs: Long, val correlation: Double,
                      val runnerUp: Double, val peaks: Int, val referencePeaks: Int,
                      val matchedSpanMs: Double, val medianAbsPeakResidualMs: Double,
                      val worstAbsPeakResidualMs: Double, val searchedLagMs: Double,
                      val peakPairsNs: List<Pair<Long, Long>>, val independentBursts: List<Anchor> = emptyList()) {
        fun toJson(nativeClocks: Boolean = false): JSONObject {
            val ringKey = if (nativeClocks) "ring_uptime_ns" else "ring_nominal_phone_ns"
            val polarKey = if (nativeClocks) "h10_sensor_ns" else "h10_phone_ns"
            return JSONObject().put(ringKey, ringNs).put(polarKey, polarNs)
            .also { if (!nativeClocks) it.put("correction_ms", (polarNs - ringNs) / 1e6) }
            .put("correlation", correlation).put("best_alternative_correlation", runnerUp)
            .put("matched_peaks", peaks).put("reference_peaks", referencePeaks)
            .put("matched_peak_span_ms", matchedSpanMs).put("median_abs_peak_residual_ms", medianAbsPeakResidualMs)
            .put("max_abs_peak_residual_ms", worstAbsPeakResidualMs).put("searched_lag_plus_minus_ms", searchedLagMs)
            .put("paired_peaks", JSONArray().apply {
                for ((ring, polar) in peakPairsNs) put(JSONObject()
                    .put(ringKey, ring).put(polarKey, polar)
                    .put("ring_minus_h10_after_endpoint_offset_ms", ((ring - ringNs) - (polar - polarNs)) / 1e6))
            }).also { json ->
                if (independentBursts.isNotEmpty()) json.put("independent_bursts", JSONArray().apply {
                    independentBursts.forEach { put(it.toJson(nativeClocks)) }
                })
            }
        }
    }

    data class Fit(val opening: Anchor, val closing: Anchor, val ringHz: Int, val nativeClocks: Boolean = false) {
        val slope = (closing.polarNs - opening.polarNs).toDouble() / (closing.ringNs - opening.ringNs)
        fun map(ringNs: Long) = Math.addExact(opening.polarNs, ((ringNs - opening.ringNs) * slope).roundToLong())
        fun toJson() = JSONObject().put("method", when {
            nativeClocks -> "ring-uptime-to-h10-two-anchor-v1"
            opening.independentBursts.isEmpty() && closing.independentBursts.isEmpty() -> "shake-two-anchor-v1"
            else -> "shake-two-anchor-multi-burst-v2"
        }).put("opening", opening.toJson(nativeClocks)).put("closing", closing.toJson(nativeClocks))
            .put("ring_to_h10_slope", slope).put("slope_minus_one_ppm", (slope - 1.0) * 1e6)
            .put("ring_sample_period_ms", 1000.0 / ringHz).put("h10_sample_period_ms", 5)
            .put("matching_grid_ms", 5).put("minimum_correlation", MIN_CORRELATION)
            .also { if (nativeClocks) it.put("peak_time_basis",
                "Peaks are extrema of interpolated acceleration envelopes on separate 5 ms grids fixed to each device clock. Anchor times may be medians between grid points.") }
            .put("minimum_alternative_margin", MIN_MARGIN)
            .put("comparable_burst_energy_fraction", COMPARABLE_ENERGY)
            .put("max_between_burst_offset_spread_ms", max(2 * STEP, SECOND / ringHz) / 1e6)
            .put("time_basis", if (nativeClocks)
                "h10_sensor_ns = opening.h10_sensor_ns + round((ring_uptime_ns - opening.ring_uptime_ns) * ring_to_h10_slope); uptime is unwrapped from the RFC4 START counter."
                else "Ring nominal phone time mapped to the H10 sample clock expressed in phone elapsed nanoseconds.")
            .put("limitation", "Two anchors determine a line. Peak residuals describe within-shake agreement. Motion transfer, clock nonlinearity and absolute phone timing remain unmeasured.")
    }

    internal data class Point(val ns: Long, val x: Double, val y: Double, val z: Double,
                              val index: Long, val segment: Long = 0)
    internal data class Motion(val ring: List<Point>, val polar: List<Point>)

    fun estimate(dir: File, opening: LongRange, closing: LongRange, ringHz: Int,
                 ringTime: (Long) -> Long, deviceClock: JointDeviceClock? = null,
                 accTime: (Long, Long) -> Long): Fit {
        val phoneWindows = listOf(opening, closing)
        val limits = searchLimits(opening, closing, ringHz).map {
            it + (deviceClock?.hints?.halfWidthNs ?: 0L)
        }
        // Match on each instrument's own fixed sampling grid. Translating the coarse START hint
        // by an arbitrary fraction of a grid step must not change the estimated peak positions.
        val windows = if (deviceClock == null) phoneWindows else phoneWindows.map {
            val first = deviceClock.phoneToH10(it.first)
            val last = deviceClock.phoneToH10(it.last)
            (first + Math.floorMod(-first, STEP))..(last - Math.floorMod(last, STEP))
        }
        val gridShift = if (deviceClock == null) 0L else {
            val h10AtStart = deviceClock.phoneToH10(deviceClock.hints.midpointNs)
            val rough = h10AtStart - deviceClock.startUptimeMs * 1_000_000L
            rough - Math.floorMod(rough, STEP)
        }
        val ringWindows = windows.map { (it.first - gridShift)..(it.last - gridShift) }
        val ring = readEnds(File(dir, "ring/imu.csv"), ringWindows, limits, true, ringTime, accTime, deviceClock)
        val polar = readEnds(File(dir, "polar/acc.csv"), windows, limits, false, ringTime, accTime, deviceClock)
        return fit(windows[0], windows[1], ringHz, Motion(ring[0], polar[0]), Motion(ring[1], polar[1]),
            limits, gridShift, deviceClock != null)
    }

    private fun searchLimits(open: LongRange, close: LongRange, ringHz: Int): List<Long> {
        require(ringHz == 50 || ringHz == 200) { "不支持此戒指 IMU 采样率" }
        require(open.first >= 0 && open.last < close.first &&
            listOf(open, close).all { it.last - it.first in 2 * SECOND..32 * SECOND }) {
            "首尾抖动窗口不完整、重叠，或未在提示时限内确认"
        }
        // 2 s covers startup uncertainty. The closing search also allows up to 0.2% drift.
        return listOf(2 * SECOND, 2 * SECOND + minOf(10 * SECOND, (close.last - open.first) / 500))
    }

    private fun readEnds(file: File, windows: List<LongRange>, limits: List<Long>, isRing: Boolean,
                         ringTime: (Long) -> Long, accTime: (Long, Long) -> Long,
                         deviceClock: JointDeviceClock?): List<List<Point>> {
        val wanted = windows.mapIndexed { i, w ->
            val pad = (if (isRing) limits[i] else 0L) + 60_000_000L
            w.first - pad..w.last + pad
        }
        val points = List(2) { ArrayList<Point>() }
        val ringField = if (deviceClock == null) "timestamp_unix_ms" else "ring_uptime_ms"
        val columns = if (isRing) listOf(ringField, "sample_index", "ax_raw", "ay_raw", "az_raw")
            else listOf("frame_index", "sample_index", "x_mg", "y_mg", "z_mg", "sensor_est_ns", "segment")
        val unitsPerG = if (isRing) 2048.0 else 1000.0
        file.bufferedReader().use { reader ->
            val header = reader.readLine()?.split(',').orEmpty()
            val idx = columns.map { header.indexOf(it) }
            require(idx.all { it >= 0 }) { "抖动对齐缺少 ${file.name} 的时间或三轴数据" }
            var rows = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (++rows % 4096 == 0 && Thread.currentThread().isInterrupted) throw InterruptedIOException("抖动对齐已暂停")
                // Skip parsing axis values and allocating split strings for the long exercise interior.
                fun field(i: Int): Long {
                    var start = 0
                    repeat(idx[i]) {
                        val comma = line.indexOf(',', start)
                        require(comma >= 0) { "抖动对齐遇到截断的 ${file.name}" }
                        start = comma + 1
                    }
                    val end = line.indexOf(',', start).let { if (it == -1) line.length else it }
                    return line.substring(start, end).toLongOrNull()
                        ?: throw IllegalArgumentException("抖动对齐遇到无效的 ${file.name} 数值")
                }
                val time = if (isRing) ringTime(field(0))
                    else if (deviceClock != null) field(5) else accTime(field(0), field(5))
                if (time !in wanted[0] && time !in wanted[1]) continue
                val point = Point(time, field(2) / unitsPerG, field(3) / unitsPerG, field(4) / unitsPerG,
                    field(1), if (isRing) 0 else field(6))
                for (k in wanted.indices) if (time in wanted[k]) {
                    require(points[k].size < (wanted[k].last - wanted[k].first) / STEP + 400) {
                        "抖动窗口的样本数超过设备采样率"
                    }
                    points[k].add(point)
                }
            }
        }
        return points
    }

    internal fun fit(open: LongRange, close: LongRange, ringHz: Int, first: Motion, last: Motion,
                     limits: List<Long> = searchLimits(open, close, ringHz),
                     gridShift: Long = 0L, nativeClocks: Boolean = false): Fit {
        fun endpoint(w: LongRange, m: Motion, name: String, maxLag: Long) =
            try { match(w, m, ringHz, maxLag, gridShift) }
            catch (e: PairingFailure) { throw PairingFailure("${name}抖动无法对齐：${e.message}", e) }
            catch (e: IllegalArgumentException) { throw IllegalArgumentException("${name}抖动无法对齐：${e.message}", e) }
        val a = endpoint(open, first, "起始", limits[0])
        val b = endpoint(close, last, "结束", limits[1])
        val span = b.ringNs - a.ringNs
        requireMatch(span >= 4 * SECOND && b.polarNs > a.polarNs) { "两次抖动间隔太短，无法建立有序时间轴" }
        val drift = (b.polarNs - a.polarNs) - span
        requireMatch(abs(drift) <= span / 500 + 2 * (SECOND / ringHz)) { "首尾抖动的时间差变化超出时钟漂移与采样分辨率范围" }
        return Fit(a, b, ringHz, nativeClocks)
    }

    /** Interpolate only within adjacent, continuous samples. Filter symmetrically, with no phase shift. */
    private fun envelope(points: List<Point>, hz: Int, origin: Long, count: Int): DoubleArray {
        requireMatch(points.size >= hz / 2) { "窗口内缺少加速度样本" }
        for (i in 1 until points.size) require(points[i].ns > points[i - 1].ns) { "窗口内设备时间倒退" }
        val xyz = Array(3) { DoubleArray(count) { Double.NaN } }
        val continuity = IntArray(points.size)
        for (i in 1 until points.size) {
            val a = points[i - 1]; val b = points[i]
            val split = b.segment != a.segment || b.index != a.index + 1 || b.ns - a.ns > 1_750_000_000L / hz
            continuity[i] = continuity[i - 1] + if (split) 1 else 0
        }
        val segment = IntArray(count) { -1 }
        var right = 0
        for (i in 0 until count) {
            val t = origin + STEP * i
            while (right < points.size && points[right].ns < t) right++
            if (right == points.size || t < points.first().ns) continue
            val b = points[right]
            val left = if (t == b.ns) right else right - 1
            if (left < 0 || continuity[left] != continuity[right]) continue
            val a = points[left]
            val f = if (a.ns == b.ns) 0.0 else (t - a.ns).toDouble() / (b.ns - a.ns)
            xyz[0][i] = a.x + (b.x - a.x) * f
            xyz[1][i] = a.y + (b.y - a.y) * f
            xyz[2][i] = a.z + (b.z - a.z) * f
            segment[i] = continuity[right]
        }
        // Norm of the change vector over 30 ms removes static gravity and is rotation invariant.
        // RMS over a further centered 25 ms suppresses single-sample spikes.
        val energy = DoubleArray(count) { Double.NaN }
        for (i in 3 until count - 3) if (segment[i - 3] >= 0 && segment[i - 3] == segment[i + 3]) {
            var sum = 0.0
            for (axis in xyz) { val delta = axis[i + 3] - axis[i - 3]; sum += delta * delta }
            energy[i] = sum
        }
        return DoubleArray(count) { i ->
            if (i < 2 || i >= count - 2) Double.NaN else
                sqrt((energy[i - 2] + energy[i - 1] + energy[i] + energy[i + 1] + energy[i + 2]) / 5)
        }
    }

    private data class Burst(val start: Int, val end: Int, val energy: Double)

    private fun comparableBursts(signal: DoubleArray, begin: Int, end: Int): List<Burst> {
        val finite = (begin..end).map { signal[it] }.filter { it.isFinite() }.sorted()
        requireMatch(finite.size >= 160) { "缺少有效抖动数据" }
        val background = finite[finite.size / 4]
        val peak = finite.last()
        requireMatch(peak >= max(0.055, background * 5)) { "胸带未检测到清晰的抖动" }
        val threshold = max(max(0.025, background * 3), peak * 0.12)
        val bursts = ArrayList<Burst>()
        var first = -1; var last = -1; var energy = 0.0
        for (i in begin..end) if (signal[i] >= threshold) {
            if (first < 0 || i - last > 330) { // The instructed pause is approximately one second.
                if (first >= 0) bursts.add(Burst(first, last, energy))
                first = i; energy = 0.0
            }
            last = i; energy += signal[i] * signal[i]
        }
        if (first >= 0) bursts.add(Burst(first, last, energy))
        val strongest = bursts.maxOfOrNull { it.energy } ?: throw PairingFailure("未检测到抖动")
        val candidates = bursts.filter { it.energy >= strongest * COMPARABLE_ENERGY }
        for (b in candidates) {
            requireMatch(b.end - b.start in 40..1400) { "动作太短或未形成独立的一组抖动" }
            requireMatch(b.start - begin >= QUIET && end - b.end >= QUIET) { "抖动前后没有足够的静止数据" }
        }
        return candidates
    }

    private fun peaks(signal: DoubleArray, begin: Int, end: Int): List<Int> {
        val maximum = (begin..end).maxOf { signal[it] }
        val threshold = max(0.025, maximum * 0.18)
        val candidates = (begin + 1 until end).filter { i ->
            signal[i] >= threshold && signal[i] > signal[i - 1] && signal[i] >= signal[i + 1]
        }.sortedByDescending { signal[it] }
        val accepted = ArrayList<Int>()
        for (i in candidates) if (accepted.none { abs(it - i) < 13 }) accepted.add(i)
        return accepted.sorted()
    }

    private fun match(window: LongRange, m: Motion, ringHz: Int, limitNs: Long, gridShift: Long): Anchor {
        val lag = (limitNs / STEP).toInt()
        val origin = window.first - (lag + 16) * STEP
        val begin = lag + 16
        val end = begin + ((window.last - window.first) / STEP).toInt()
        val length = end + lag + 17
        val p = envelope(m.polar, 200, origin, length)
        val ringOrigin = origin - gridShift
        val r = envelope(m.ring, ringHz, ringOrigin, length)
        // Every comparably energetic burst must match independently over the full lag range.
        // A convenient subset could hide a second explanation or a change in device clock.
        val anchors = comparableBursts(p, begin, end).map { matchBurst(it, p, r, lag, origin, ringOrigin, limitNs) }
        if (anchors.size == 1) return anchors.single()
        val offsets = anchors.map { it.ringNs - it.polarNs }
        requireMatch(offsets.max() - offsets.min() <= max(2 * STEP, SECOND / ringHz)) {
            "多组动作各自匹配，但给出的两端时间差不一致"
        }
        // Equal weight per burst so a longer burst cannot outvote a conflicting shorter one.
        val baseOffset = offsets.first()
        val offset = baseOffset + median(offsets.map { (it - baseOffset).toDouble() }).roundToLong()
        val first = anchors.first().polarNs
        val polar = first + median(anchors.map { (it.polarNs - first).toDouble() }).roundToLong()
        val pairs = anchors.flatMap { it.peakPairsNs }
        val errors = pairs.map { (ring, h10) -> abs((ring - h10) - offset) / 1e6 }
        requireMatch(median(errors) <= 15 && errors.max() <= 40) { "多组动作不能用同一时间差解释全部配对峰" }
        // The top-level correlation and alternative describe the least decisive accepted burst.
        val limiting = anchors.minBy { it.correlation - it.runnerUp }
        return Anchor(polar + offset, polar, limiting.correlation, limiting.runnerUp, pairs.size,
            anchors.sumOf { it.referencePeaks }, (pairs.last().second - pairs.first().second) / 1e6,
            median(errors), errors.max(), limitNs / 1e6, pairs, anchors)
    }

    private fun matchBurst(burst: Burst, p: DoubleArray, r: DoubleArray, lag: Int, origin: Long,
                           ringOrigin: Long, limitNs: Long): Anchor {
        val lo = burst.start - QUIET
        val hi = burst.end + QUIET
        requireMatch((lo..hi).all { p[it].isFinite() }) { "胸带抖动波形中间缺样" }
        val n = hi - lo + 1
        val mean = (lo..hi).sumOf { p[it] } / n
        val power = (lo..hi).sumOf { (p[it] - mean) * (p[it] - mean) }
        val scores = DoubleArray(2 * lag + 1) { Double.NEGATIVE_INFINITY }
        for (shift in -lag..lag) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("抖动对齐已暂停")
            var sum = 0.0; var sum2 = 0.0; var dot = 0.0; var maximum = 0.0
            for (j in lo..hi) {
                val y = r[j + shift]
                if (!y.isFinite()) { sum = Double.NaN; break }
                sum += y; sum2 += y * y; dot += (p[j] - mean) * y; maximum = max(maximum, y)
            }
            val v = sum2 - sum * sum / n
            if (maximum >= 0.055 && v > 1e-10) scores[shift + lag] = dot / sqrt(power * v)
        }
        val best = scores.indices.maxByOrNull { scores[it] }!!
        val score = scores[best]
        requireMatch(score >= MIN_CORRELATION) { "两端抖动波形不相符或戒指中间缺样" }
        requireMatch(best in 3 until scores.lastIndex - 2 && scores[best - 2].isFinite() && scores[best + 2].isFinite()) {
            "最佳匹配过于靠近有效数据或搜索边界"
        }
        // Compare distinct offsets including matching a neighbouring swing in a repeated pattern.
        val alternatives = scores.indices.filter { abs(it - best) >= 13 && scores[it].isFinite() }
        requireMatch(alternatives.size >= 10) { "缺少可用于区分相邻动作的有效波形" }
        val runner = alternatives.maxOf { scores[it] }
        requireMatch(score - runner >= MIN_MARGIN) { "多种峰配对的相关性过于接近" }
        val shift = best - lag
        val pp = peaks(p, lo, hi)
        val rp = peaks(r, lo + shift, hi + shift)
        val pairs = pp.mapNotNull { i ->
            val candidates = rp.filter { abs(it - i - shift) <= 8 }
            if (candidates.size != 1) null else i to candidates.single()
        }.filter { (i, j) -> pp.count { abs(j - it - shift) <= 8 } == 1 }
        requireMatch(pairs.size >= 3 && pairs.size * 2 >= max(pp.size, rp.size)) { "能独立配对的抖动峰太少" }
        val span = (pairs.last().first - pairs.first().first) * 5.0
        requireMatch(span >= 180) { "有效峰集中在一次瞬时尖峰附近" }
        val refinements = pairs.map { (i, j) -> (j - i).toDouble() }
        val correction = median(refinements)
        val errors = refinements.map { abs(it - correction) * 5.0 }
        requireMatch(abs(correction - shift) <= 4 && median(errors) <= 15 && errors.max() <= 40) {
            "各峰的相对时间或峰间距不一致"
        }
        val positionNs = (median(pairs.map { it.first.toDouble() }) * STEP).roundToLong()
        return Anchor(ringOrigin + positionNs + (correction * STEP).roundToLong(), origin + positionNs, score, runner, pairs.size,
            pp.size, span, median(errors), errors.max(), limitNs / 1e6,
            pairs.map { (pi, ri) -> (ringOrigin + ri * STEP) to (origin + pi * STEP) })
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        return (s[(s.size - 1) / 2] + s[s.size / 2]) / 2
    }
}
