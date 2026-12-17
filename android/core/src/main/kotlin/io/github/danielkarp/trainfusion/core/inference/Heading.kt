package io.github.danielkarp.trainfusion.core.inference

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The train's compass heading of travel through the ride so far, for the station layer's
 * compass update: model/stations.py's `_heading_meas(causal=True)`, worked out afresh at each
 * stop from the seconds since the first one. A port of ios/TrainRecorder/Inference/Heading.swift.
 *
 * The direction of travel is the one the horizontal acceleration (in the gyro frame) follows
 * the believed speed changes along, fitted in a window of a minute around each second (so a
 * curve between two stations gives each its own bearing), with the zero smoothed as a random
 * walk; the OS's attitude turns it into a compass bearing. Seconds are left out where the fit
 * is poor, where the magnetometer's calibration is, and for good once magnetic north has moved
 * too far in the gyro frame within five minutes (north should stay put there however the phone
 * and the train turn).
 */
object TravelHeading {
    /** What is needed of one second. */
    class Second(
        val accLive: Vec3,  // mean specific force in the gyro frame, g
        val liveQ: Quat,  // the phone's attitude in that frame
        val turning: Double,  // rad/s rms
        val attitude: Quat?,  // the OS's: phone axes -> world (x magnetic north, y west, z up)
        val magAccuracy: Int?,
    )

    /** Degrees true per second of `s` (NaN: not known), or null if there is nothing usable. `v`: the speed believed in each of those seconds. */
    fun measure(s: List<Second>, v: DoubleArray, model: Model): DoubleArray? {
        val L = s.size
        val al = model.along
        val st = model.stations
        if (L < 15 || L != v.size || s.any { it.attitude == null }) return null
        val g = al.getValue("G")

        // the horizontal acceleration: the reading less its mean over BASE_S around it, across
        // that mean (features/motion.py, horizontal)
        val base = model.motion.getValue("BASE_S").toInt()
        val cum = Array(L + 1) { Vec3() }
        for (i in 0 until L) cum[i + 1] = cum[i] + s[i].accLive
        val e1 = Array(L) { Vec3() }
        val e2 = Array(L) { Vec3() }
        val h = Array(L) { Vec2() }
        var e = Vec3()
        for (i in 0 until L) {
            val lo = i - base / 2
            val hi = i + base - base / 2 - 1  // (the edges hold the end values)
            var sum = cum[min(hi, L - 1) + 1] - cum[max(lo, 0)]
            if (lo < 0) sum += s[0].accLive * (-lo).toDouble()
            if (hi > L - 1) sum += s[L - 1].accLive * (hi - (L - 1)).toDouble()
            val mean = sum / base.toDouble()
            val up = mean / mean.length
            if (i == 0) {
                e = up cross Vec3(1.0, 0.0, 0.0)
                if (e.length < 0.1) e = up cross Vec3(0.0, 1.0, 0.0)
            }
            e -= (e dot up) * up
            e /= e.length
            e1[i] = e
            e2[i] = up cross e
            val d = (s[i].accLive - mean) * g
            h[i] = Vec2(d dot e1[i], d dot e2[i])
        }

        // per step t -> t + 1 (model/along.py, steps and turned)
        val hs = h.copyOf()
        val turning = DoubleArray(L)
        val turn = DoubleArray(L)
        val dv = DoubleArray(L)
        for (t in 0 until L - 1) {
            hs[t] = (h[t] + h[t + 1]) / 2.0
            turning[t] = max(s[t].turning, s[t + 1].turning)
            turn[t] = turnBetween(s[t].liveQ, s[t + 1].liveQ)
            dv[t] = v[t + 1] - v[t]
        }
        turning[L - 1] = s[L - 1].turning
        val maxDv = al.getValue("MAX_DV")
        val sd = DoubleArray(L) { hypot(al.getValue("ACCEL_SD"), al.getValue("ACCEL_SD_PER_RAD_S") * turning[it]) }
        val r = DoubleArray(L) { t ->
            val a = al.getValue("ACCEL_SD")
            val b = al.getValue("ZERO_SD_PER_RAD_S") * turning[t]
            val c = al.getValue("ZERO_DV_SD")
            if (abs(dv[t]) <= maxDv) a * a + b * b + c * c else 1e6
        }
        val zw = al.getValue("ZERO_WALK")
        val zwr = al.getValue("ZERO_WALK_PER_RAD")
        val q = DoubleArray(L) { zw * zw + (zwr * turn[it]) * (zwr * turn[it]) }

        // the direction and the zero, in turn
        var zero: Array<Vec2>? = null
        val u = Array(L) { Vec2() }
        val gain = DoubleArray(L)
        var slopeSd = DoubleArray(L)
        repeat(model.motion.getValue("N_REFINE").toInt()) {
            val z = zero
            val fit = localAxis(
                if (z == null) hs else Array(L) { hs[it] - z[it] }, dv, sd, maxDv,
                st.getValue("HEADING_AXIS_S"), st.getValue("HEADING_AXIS_STEP_S").toInt(),
            )
            slopeSd = fit.second
            for (t in 0 until L) {
                gain[t] = fit.first[t].length
                u[t] = -fit.first[t] / max(gain[t], 1e-9)
            }
            val rest = Array(L) { hs[it] + u[it] * dv[it] }
            val zx = smoothWalk(DoubleArray(L) { rest[it].x }, r, q)
            val zy = smoothWalk(DoubleArray(L) { rest[it].y }, r, q)
            zero = Array(L) { Vec2(zx[it], zy[it]) }
        }
        val used = BooleanArray(L) { gain[it] >= al.getValue("MIN_GAIN") && slopeSd[it] <= st.getValue("HEADING_MAX_SLOPE_SD") }
        used[L - 1] = false
        if (!used.any { it }) return null

        // onto the compass (features/motion.py, compass), where the magnetometer is calibrated
        val out = DoubleArray(L) { Double.NaN }
        val minAccuracy = st.getValue("MIN_MAG_ACCURACY").toInt()
        for (t in 0 until L) {
            if (!used[t] || (s[t].magAccuracy ?: 0) < minAccuracy) continue
            val inFrame = u[t].x * e1[t] + u[t].y * e2[t]
            val world = s[t].attitude!!.rotate(s[t].liveQ.conjugate.rotate(inFrame))
            val deg = (atan2(-world.y, world.x) * 180 / PI + model.track.declination) % 360.0
            out[t] = if (deg < 0) deg + 360 else deg
        }

        // ... and until magnetic north has drifted in the gyro frame (features/motion.py, compass_drift)
        val th = DoubleArray(L)
        fun inGyroFrame(t: Int, x: Vec3) = s[t].liveQ.rotate(s[t].attitude!!.conjugate.rotate(x))
        var north = inGyroFrame(0, Vec3(1.0, 0.0, 0.0))
        for (t in 1 until L) {
            val now = inGyroFrame(t, Vec3(1.0, 0.0, 0.0))
            val up = inGyroFrame(t, Vec3(0.0, 0.0, 1.0))
            th[t] = th[t - 1] + atan2((north cross now) dot up, north dot now) * 180 / PI
            north = now
        }
        val window = st.getValue("HEADING_DRIFT_WINDOW_S").toInt()
        val maxDrift = st.getValue("HEADING_MAX_DRIFT")
        for (t in 0 until L) {
            var hi = Double.NEGATIVE_INFINITY
            var lo = Double.POSITIVE_INFINITY
            for (k in max(0, t - window + 1)..t) { hi = max(hi, th[k]); lo = min(lo, th[k]) }
            if (hi - lo > maxDrift) {
                for (k in t until L) out[k] = Double.NaN
                break
            }
        }
        return if (out.any { it.isFinite() }) out else null
    }

    /**
     * The slope of h on the speed change dv (and a constant), weighted by 1 / sd^2 (0 beyond
     * maxDv) in a Gaussian window around each second, and that slope's standard error: fitted
     * at centres `step` apart and interpolated (model/stations.py, _local_axis).
     */
    private fun localAxis(
        h: Array<Vec2>, dv: DoubleArray, sd: DoubleArray, maxDv: Double, window: Double, step: Int,
    ): Pair<Array<Vec2>, DoubleArray> {
        val L = dv.size
        val w0 = DoubleArray(L) { if (abs(dv[it]) <= maxDv) 1 / (sd[it] * sd[it]) else 0.0 }
        val bell = DoubleArray(L + step) { exp(-0.5 * (it / window) * (it / window)) }
        val centres = (0 until L + step step step).toList()
        val slopes = Array(centres.size) { Vec2() }
        val sds = DoubleArray(centres.size)
        for ((i, c) in centres.withIndex()) {
            var sxx = 0.0
            var sx1 = 0.0
            var s11 = 0.0
            var sxh = Vec2()
            var s1h = Vec2()
            for (t in 0 until L) {
                if (w0[t] <= 0) continue
                val w = bell[abs(t - c)] * w0[t]
                sxx += w * dv[t] * dv[t]; sx1 += w * dv[t]; s11 += w
                sxh += (w * dv[t]) * h[t]; s1h += w * h[t]
            }
            sxx += 1e-9; s11 += 1e-9
            val det = sxx * s11 - sx1 * sx1
            slopes[i] = (s11 * sxh - sx1 * s1h) / det
            sds[i] = sqrt(max(s11 / max(det, 1e-18), 0.0))
        }
        val slope = Array(L) { Vec2() }
        val out = DoubleArray(L)
        for (t in 0 until L) {
            val i = t / step
            val f = (t - i * step).toDouble() / step
            slope[t] = slopes[i] + f * (slopes[i + 1] - slopes[i])
            out[t] = sds[i] + f * (sds[i + 1] - sds[i])
        }
        return Pair(slope, out)
    }

    /**
     * A random walk (steps of variance q[t]) seen as y[t] in noise of variance r[t]: its mean
     * given all of y (a Kalman filter, then Rauch-Tung-Striebel; model/along.py, smooth_walk).
     */
    private fun smoothWalk(y: DoubleArray, r: DoubleArray, q: DoubleArray): DoubleArray {
        val T = y.size
        val m = DoubleArray(T)
        val p = DoubleArray(T)
        val mPred = DoubleArray(T)
        val pPred = DoubleArray(T)
        var mean = 0.0
        var v = 1.0
        for (t in 0 until T) {
            mPred[t] = mean; pPred[t] = v
            val k = v / (v + r[t])
            mean += k * (y[t] - mean)
            v *= (1 - k)
            m[t] = mean; p[t] = v
            v += q[t]
        }
        for (t in T - 2 downTo 0) m[t] += p[t] / pPred[t + 1] * (m[t + 1] - mPred[t + 1])
        return m
    }
}
