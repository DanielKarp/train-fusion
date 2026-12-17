package io.github.danielkarp.trainfusion.core.inference

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The online version of phone-sensor-fusion's model: per second, phone state ->
 * emissions -> one forward step of the HMM over (mode, regime, speed), weighed by the
 * along-track acceleration -> stops -> at each stop, the station layer. Only the past is
 * used. Not thread-safe: use from one thread.
 * A port of ios/TrainRecorder/Inference/Engine.swift; see there (and docs/recorder.md,
 * "Online inference") for the reasoning.
 *
 * Two beliefs are kept, because one measurement (the accelerometer's line spectrum, for
 * the wheel-rotation lines) arrives about 3 s after the second it describes:
 *  - the *settled* belief, 3 s behind, which has every measurement of its second;
 *  - the *current* belief: the settled one stepped forward through the seconds since,
 *    using everything already in for them (all but those lines). It is exactly the belief
 *    about now given all that has arrived, and is what gets shown. It is recomputed each
 *    second (three extra forward steps), so nothing in it is ever double-counted.
 * Stops and the station layer advance with the settled belief.
 *
 * The along-track acceleration is model/infer.py's online filter: the reading in the
 * gyro frame, in any phone state, along a direction and about a zero that a tracker
 * ([AlongLive]) keeps a belief about. A second filter runs alongside without the
 * acceleration (`blind`); the tracker learns from the speed changes the two agree on.
 *
 * The rumble is weighed by the gain offset [RumbleLive] learns as it goes, from a third
 * filter without the rumble (`noRumble`), on each step (its AR(1) residual).
 *
 * Stops and the station layer are model/stations.py's, run causally (`localise(causal=True)`):
 *  - the first stop is when a door chime, opening or closing, has been heard for 1 s;
 *    after it, each time the filter has had the train standing for 10 s after moving for
 *    20 s;
 *  - at each stop the filter's beliefs since the first stop are smoothed given
 *    everything up to then (a backward pass), and the station layer is run again over
 *    all the stops so far on those speeds, with the yaw rate along each leg (the gyro's
 *    where the phone rests, else the one the sideways acceleration implies) and the
 *    compass heading of travel. Any stop may be false (not at a station).
 *
 * One thing can't be as the pipeline has it: the gyro's yaw rate is taken per resting
 * stretch, about the stretch's mean vertical and less its median; the pipeline takes
 * those over the whole stretch, this over the stretch as far as it has got at each stop.
 * With [Options.causal] (no gyro yaw) the beliefs should match the pipeline's run the
 * same way throughout; with [Options.exact] (no acceleration, yaw or heading) likewise
 * (app/compare.py).
 *
 * `deviceMotion`: whether the OS's fused device motion will be fed ([FeatureExtractor]).
 * `timetable`: the stop patterns the station layer weighs and the trips running
 * ([Schedule.timetable]); null, only the all-stations fallback and no trips.
 */
class InferenceEngine(
    val model: Model,
    val options: Options = Options(),
    deviceMotion: Boolean = true,
    private val timetable: RideTimetable? = null,
) {
    data class Options(
        val accel: Boolean = true,  // the along-track acceleration, and with it the yaw rate from the sideways one
        val gyroYaw: Boolean = true,  // the gyro's yaw rate, phone resting
        val heading: Boolean = true,
    ) {
        companion object {
            val causal = Options(gyroYaw = false)
            val exact = Options(accel = false, gyroYaw = false, heading = false)
        }
    }

    /** What a step out of a second needs of that second. */
    private class From(
        val accLive: Vec3,
        val liveQ: Quat,
        val turning: Double,  // rad/s rms
        val resting: Boolean,
        val liveOK: Boolean,
        val rumbleDb: Double,
    )

    /** The hidden-state belief and what rides along with it. [copy] is Swift's value copy. */
    private class Filter(
        var alpha: DoubleArray,
        var blind: DoubleArray,  // the same filter without the acceleration
        var tracker: AlongLive? = null,  // (not before the gyro frame can be used)
        var from: From? = null,  // the second this belief is about; null before the first
        // the rumble's gain offset (null: no rumble in the model), learnt from a filter
        // without the rumble, from the first door chime heard on
        var rumble: RumbleLive?,
        var noRumble: DoubleArray,
        var seenChime: Boolean = false,
    ) {
        fun copy() = Filter(alpha.copyOf(), blind.copyOf(), tracker?.copy(), from, rumble?.copy(), noRumble.copyOf(), seenChime)
    }

    /** What a step did, beyond the belief. */
    private class Step(
        var b: DoubleArray,  // the emission likelihoods used, scaled to a maximum of 1 (the rumble's included)
        var factor: FloatArray? = null,  // the acceleration's weight on each speed change (null: none)
        var yawCross: Double? = null,  // the yaw rate the sideways acceleration implied in the second stepped from
        var reading: Double? = null,  // m/s^2 along the track, where the direction is known
        var ar: RumbleLive.Obs? = null,  // the rumble's AR(1) observation on the step, if it weighed it
    )

    /** A second whose prompt measurements are in but whose accelerometer spectrum isn't. */
    private class Pending(
        val frame: Frame,
        val lb: DoubleArray,  // log emissions from everything prompt
        val phone: DoubleArray,
        val phoneState: Int,
        val toneRel: DoubleArray,  // the motor tone's relative log-likelihood per speed
        val toneSteady: FloatArray,  // the audio line spectrum with its steady lines out
        val heard: Boolean,  // a door-open chime is heard: the step into this second may re-anchor
        val anyChime: Boolean,  // a door chime, opening or closing, is heard
    ) {
        val from: From
            get() = From(
                frame.accLive, frame.liveQ, 10.0.pow(frame.gyroRms.toDouble()),
                phone[0] > 0.5, frame.liveOK, frame.rumbleDb.toDouble(),
            )
    }

    /** A settled second from the first stop on: what smoothing up to a later stop needs. */
    private class Kept(
        val alpha: FloatArray,  // the filter's belief
        val b: FloatArray,  // the emission likelihoods, scaled to a maximum of 1
        val heard: Boolean,  // for the step into this second
        val factor: FloatArray?,  // the acceleration's weight on the step into this second
        val ar: RumbleLive.Obs?,  // the rumble's AR(1) observation on the step into this second
    )

    /** A settled second, from the start: what the station layer's measurements are made from. */
    private class Second(
        val accMean: Vec3,
        val gyroMean: Vec3,
        val pRest: Double,
        val heading: TravelHeading.Second,
        var yawCross: Double? = null,  // known once the next second is settled
    )

    /** For checking the port (below). */
    class AccelSpec(val second: Int, val spec: FloatArray, val steady: FloatArray)
    class Settled(val second: Int, val v: Double, val moving: Double)  // what the pipeline calls v_filt
    class Tracked(val second: Int, val u: Vec2, val known: Boolean, val yawCross: Double?)

    val features = FeatureExtractor(model, deviceMotion)
    private val n = model.n
    private val nSt = model.n_stopped
    private val nV = model.n_v
    private val nR = model.n_r
    // the transition matrix's nonzeros (without the re-anchor), and the speed change of
    // each as an index into dvs: those between two standing states, and the rest
    private val sFrom: IntArray
    private val sTo: IntArray
    private val sP: DoubleArray
    private val mFrom: IntArray
    private val mTo: IntArray
    private val mP: DoubleArray
    private val mDv: IntArray
    private val dvs: DoubleArray  // the distinct speed changes of a step, the re-anchor's included
    private val reDv: IntArray  // per state: the speed change of its re-anchor (to a stand), in dvs
    private val dv0: Int  // no speed change, in dvs
    private val jump: BooleanArray  // per state: a re-anchor from it is a speed change no train makes
    // the rumble's AR(1) residual: the distinct expected innovations (mu[to] - phi mu[from])
    // of the transitions, and each transition's, as an index into them
    private val rumble: RumbleLive?
    private val dmus: DoubleArray
    private val sDmu: IntArray
    private val mDmu: IntArray
    private var settled: Filter
    private val pending = ArrayList<Pending>()
    private var phone = doubleArrayOf(1.0 / 3, 1.0 / 3, 1.0 / 3)
    private var lastPrepared: Pending? = null
    private val toneRecent = ArrayList<Double>()  // evidence over the last few seconds, for the status display
    private val wheelRecent = ArrayList<Double?>()

    /**
     * For checking the port: the latest prompt frame (and its audio line spectrum with the
     * steady lines out), the latest accelerometer spectrum before and after (and which
     * second it belongs to), the settled belief, and what the acceleration's tracker
     * believed after the latest settled step (out of second `second`).
     */
    var lastFrame: Frame? = null
        private set
    var lastToneSteady: FloatArray? = null
        private set
    var lastAccelSpec: AccelSpec? = null
        private set
    var lastSettled: Settled? = null
        private set
    var lastTracked: Tracked? = null
        private set

    /**
     * Also for checking the port: given every second's line spectra as they are made, the
     * audio's with its prompt frame (`tone`), the accelerometer's when it arrives.
     */
    var spectra: ((tone: FloatArray?, accel: FloatArray?) -> Unit)? = null

    // the line spectra of the recent past, as excess power over the floor (for taking out steady lines)
    private val toneHistory = SteadyLines()
    private val accelHistory = SteadyLines()

    // stops (settled): model/stations.py's stops()
    private val chimeRun = doubleArrayOf(0.0, 0.0)  // door-open / door-close chime heard so far in a row
    private var movingRun = 0
    private var standingRun = 0
    private var standStart = 0
    private var leg = false  // has moved long enough since the last stop for a stand to count
    private val stopTimes = ArrayList<Int>()
    private val stopStood = ArrayList<Int>()
    private val legs = ArrayList<Double>()
    private val openEdges = ArrayList<Int>()  // leading edges of the door chimes (settled)
    private val closeEdges = ArrayList<Int>()
    private var openArmed = true
    private var closeArmed = true
    private val kept = ArrayList<Kept>()  // from the first stop on
    private val seconds = ArrayList<Second>()  // every settled second
    private var since = 0.0  // m since the latest stop, by the settled belief
    private val stationLayer: StationLayer

    companion object {
        private const val EVIDENCE_SPAN = 5
    }

    init {
        val dvIndex = HashMap<Double, Int>()
        val dvList = ArrayList<Double>()
        // (Swift's dictionary takes -0.0 for 0.0; a boxed Kotlin Double doesn't)
        fun index(d: Double): Int {
            val key = if (d == 0.0) 0.0 else d
            dvIndex[key]?.let { return it }
            dvIndex[key] = dvList.size
            dvList.add(key)
            return dvList.size - 1
        }
        val sf = ArrayList<Int>()
        val st = ArrayList<Int>()
        val sp = ArrayList<Double>()
        val mf = ArrayList<Int>()
        val mt = ArrayList<Int>()
        val mp = ArrayList<Double>()
        val md = ArrayList<Int>()
        for (t in model.transitions) {
            val i = t[0].toInt()
            val j = t[1].toInt()
            if (i < model.n_stopped && j < model.n_stopped) {
                sf.add(i); st.add(j); sp.add(t[2])
            } else {
                mf.add(i); mt.add(j); mp.add(t[2]); md.add(index(model.v[j] - model.v[i]))
            }
        }
        dv0 = index(0.0)
        reDv = IntArray(model.v.size) { index(-model.v[it]) }
        jump = BooleanArray(model.v.size) { model.v[it] > model.along.getValue("MAX_DV") }
        sFrom = sf.toIntArray(); sTo = st.toIntArray(); sP = sp.toDoubleArray()
        mFrom = mf.toIntArray(); mTo = mt.toIntArray(); mP = mp.toDoubleArray(); mDv = md.toIntArray()
        dvs = dvList.toDoubleArray()
        rumble = model.level["rumble"]?.let { RumbleLive(it, model) }
        val mu = model.level["rumble"]?.mu
        if (rumble != null && rumble.usesAR && mu != null) {
            val at = HashMap<Double, Int>()
            val list = ArrayList<Double>()
            fun index2(i: Int, j: Int): Int {
                val d = mu[j] - rumble.phi * mu[i]
                val key = if (d == 0.0) 0.0 else d
                at[key]?.let { return it }
                at[key] = list.size
                list.add(key)
                return list.size - 1
            }
            sDmu = IntArray(sFrom.size) { index2(sFrom[it], sTo[it]) }
            mDmu = IntArray(mFrom.size) { index2(mFrom[it], mTo[it]) }
            dmus = list.toDoubleArray()
        } else {
            dmus = DoubleArray(0); sDmu = IntArray(0); mDmu = IntArray(0)
        }
        settled = Filter(model.prior.copyOf(), model.prior.copyOf(), rumble = rumble?.copy(), noRumble = model.prior.copyOf())
        stationLayer = StationLayer(model, timetable?.patterns)
    }

    /** The belief about every second that has become available since the last call. */
    fun process(): List<Belief> {
        val out = ArrayList<Belief>()
        while (true) out.add(processNext() ?: break)
        return out
    }

    /** The current belief about the next second whose prompt measurements are in, if any. */
    fun processNext(): Belief? {
        if (!features.promptReady) return null
        val frame = features.makePromptFrame()
        lastFrame = frame
        spectra?.invoke(frame.toneSpec, null)
        val prepared = prepare(frame)
        lastPrepared = prepared
        lastToneSteady = prepared.toneSteady
        pending.add(prepared)
        // settle every second whose accelerometer spectrum has now arrived
        while (features.lateReady && pending.isNotEmpty()) {
            val spec = features.makeAccelSpec()
            settle(pending.removeAt(0), spec)
        }
        // the current belief: the settled one carried through what is still pending
        val now = settled.copy()
        var ahead = 0.0  // m beyond the settled belief
        var reading: Double? = null
        for (p in pending) {
            reading = advance(now, p.lb, p).reading
            ahead += travelled(now.alpha)
        }
        val b = summarise(now.alpha, frame.second)
        b.phoneP = phone
        b.accelInUse = now.tracker?.u?.known ?: false
        b.accelReading = if (b.accelInUse) reading else null
        b.accelDial = now.tracker?.dial(frame.liveQ, frame.second + 0.5)  // (liveQ: at the second's middle)
        b.stops = stopTimes.size
        b.legs = legs.toList()
        b.distanceSinceStop = since + ahead
        b.stations = stationLayer.top(5)
        b.patterns = stationLayer.patterns.zip(stationLayer.patternP.toList()).map { (pat, p) ->
            Belief.Pattern(pat.name, pat.route, pat.direction == 0, pat.isUnknown, p)
        }
        b.pReal = stationLayer.pReal
        b.place = stationLayer.place(since + ahead)
        b.stopLog = stopLog()
        val (trip, schedule) = trip(b)
        b.trip = trip
        b.schedule = schedule
        (pending.lastOrNull() ?: lastPrepared)?.let { p ->
            toneRecent.add(evidence(p.toneRel, b.speedMean))
            if (toneRecent.size > EVIDENCE_SPAN) toneRecent.removeAt(0)
        }
        b.toneEvidence = if (toneRecent.isEmpty()) null else toneRecent.sum() / toneRecent.size
        val wheel = wheelRecent.filterNotNull()
        b.wheelEvidence = if (wheelRecent.lastOrNull() == null || wheel.isEmpty()) null else wheel.sum() / wheel.size
        return b
    }

    /** Everything about a second that doesn't wait for the accelerometer spectrum. */
    private fun prepare(f: Frame): Pending {
        // phone state (forward filter on the gyro level)
        val ph = model.phone
        val q = ph.`switch`
        var best = Double.NEGATIVE_INFINITY
        val ll = DoubleArray(3)
        for (s in 0 until 3) {
            val z = (f.gyroRms.toDouble() - ph.mean[s]) / ph.sd[s]
            ll[s] = -0.5 * z * z - ln(ph.sd[s])
            best = max(best, ll[s])
        }
        val total = phone[0] + phone[1] + phone[2]
        val next = DoubleArray(3)
        var sum = 0.0
        for (s in 0 until 3) {
            next[s] = (phone[s] * (1 - q) + (total - phone[s]) * 0.5 * q) * exp(ll[s] - best)
            sum += next[s]
        }
        phone = DoubleArray(3) { next[it] / sum }
        val state = argmaxFirst(3) { phone[it] }

        // emissions from the prompt measurements
        val lb = DoubleArray(n)
        for ((name, x, st) in listOf(
            Triple("open", f.openChime, model.open_chime_state), Triple("close", f.closeChime, model.close_chime_state),
        )) {
            val cat = (if (x.toDouble() >= model.chime_edges[0]) 1 else 0) + (if (x.toDouble() >= model.chime_edges[1]) 1 else 0)
            val c = model.chime.getValue(name)
            for (k in 0 until n) lb[k] += c.log_out[cat]
            lb[st] += c.log_in[cat] - c.log_out[cat]
        }
        val toneSteady = toneHistory.removeSteady(f.toneSpec, model.steady.getValue("tone"))
        val toneRel = addComb(model.tone, toneSteady, lb)
        // (the rumble is weighed in each step, by the gain offset learnt so far: advance)
        if (state == 0) {  // vibration levels: a resting phone only
            for ((b, name) in listOf("vib_low", "vib_high").withIndex()) {
                model.level["${name}_resting"]?.let { addLevel(it, f.vibDb[b].toDouble(), lb) }
            }
        }
        return Pending(
            f, lb, phone, state, toneRel, toneSteady,
            heard = f.openChime.toDouble() >= model.chime_edges[0],
            anyChime = f.openChime.toDouble() >= model.chime_edges[0] || f.closeChime.toDouble() >= model.chime_edges[0],
        )
    }

    /**
     * A second's accelerometer spectrum has arrived: finish its emissions and make it part
     * of the settled belief; find stops and run the station layer at each.
     */
    private fun settle(p: Pending, accelSpec: FloatArray) {
        val t = p.frame.second
        spectra?.invoke(null, accelSpec)
        val steady = accelHistory.removeSteady(accelSpec, model.steady.getValue("accel"))
        lastAccelSpec = AccelSpec(t, accelSpec, steady)
        val lb = p.lb.copyOf()
        var wheelRel: DoubleArray? = null
        if (p.phoneState < 2) model.wheel[if (p.phoneState == 0) "resting" else "held"]?.let { wheelRel = addComb(it, steady, lb) }
        val step = advance(settled, lb, p)
        val b = summarise(settled.alpha, t)
        lastSettled = Settled(t, b.speedMean, b.modeP[0])
        if (t > 0) {
            seconds[t - 1].yawCross = step.yawCross
            settled.tracker?.u?.let { lastTracked = Tracked(t - 1, it.u, it.known, step.yawCross) }
        }
        wheelRecent.add(wheelRel?.let { evidence(it, b.speedMean) })
        if (wheelRecent.size > EVIDENCE_SPAN) wheelRecent.removeAt(0)
        val f = p.frame
        seconds.add(Second(
            f.accMean, f.gyroMean, p.phone[0],
            TravelHeading.Second(f.accLive, f.liveQ, p.from.turning, f.attitude, f.magAccuracy),
        ))

        // stops (model/stations.py: start, stops_from)
        val stand = b.modeP[0] < 0.5
        if (stand) {
            if (standingRun == 0) standStart = t
            movingRun = 0; standingRun += 1
        } else {
            movingRun += 1; standingRun = 0
        }
        var stop = false
        if (stopTimes.isEmpty()) {
            val s = model.stations
            for ((k, x) in listOf(p.frame.openChime, p.frame.closeChime).withIndex()) {
                chimeRun[k] = if (x.toDouble() >= s.getValue("START_CHIME_MIN")) chimeRun[k] + x.toDouble() else 0.0
                if (chimeRun[k] >= s.getValue("START_CHIME_S")) stop = true
            }
            if (stop) { movingRun = 0; standingRun = 0 }  // (the rule counts from the second after)
        } else {
            leg = leg || movingRun >= model.stations.getValue("STAND_AFTER_MOVING_S").toInt()
            if (leg && standingRun >= model.stations.getValue("STAND_MIN_S").toInt()) {
                stop = true
                leg = false
            }
        }
        if (stop || kept.isNotEmpty()) {
            kept.add(Kept(
                FloatArray(n) { settled.alpha[it].toFloat() }, FloatArray(n) { step.b[it].toFloat() }, p.heard,
                step.factor, step.ar,
            ))
        }
        if (stop) {
            stopStood.add(if (stand) standStart else t)  // (the start of this stand: the counters are reset, not standStart)
            stopTimes.add(t)
            localise()
            since = 0.0
        } else if (stopTimes.isNotEmpty()) {
            since += travelled(settled.alpha)
        }

        // the leading edges of the door chimes, for the log of stops
        val pOpen = settled.alpha[model.open_chime_state]
        val pClose = settled.alpha[model.close_chime_state]
        if (openArmed && pOpen > 0.5) { openArmed = false; openEdges.add(t) } else if (pOpen < 0.1) openArmed = true
        if (closeArmed && pClose > 0.5) { closeArmed = false; closeEdges.add(t) } else if (pClose < 0.1) closeArmed = true
    }

    /**
     * The station layer at the stop just found: smooth the filter's beliefs since the first
     * stop given everything up to now, and run the layer over every stop so far on the
     * speeds that gives (model/stations.py, localise(causal=True)).
     */
    private fun localise() {
        val base = stopTimes[0]
        val m = kept.size  // seconds base ... base + m - 1, the last one this stop
        val pr = model.p_reanchor
        val chime = model.open_chime_state
        val v = DoubleArray(m)
        val stand = BooleanArray(m)
        val beta = DoubleArray(n) { 1.0 }
        val next = DoubleArray(n)
        val gamma = DoubleArray(n)
        for (i in m - 1 downTo 0) {
            if (i < m - 1) {
                // beta_i = A_(i -> i+1) (b_(i+1) * beta_(i+1)), rescaled
                val k = kept[i + 1]
                for (s in 0 until n) next[s] = k.b[s].toDouble() * beta[s]
                for (s in 0 until n) beta[s] = 0.0
                val f = k.factor
                val (sp, mp) = k.ar?.let { arWeighed(it) } ?: (sP to mP)
                val stay = f?.get(dv0)?.toDouble() ?: 1.0
                for (e in sFrom.indices) beta[sFrom[e]] += sp[e] * stay * next[sTo[e]]
                if (f != null) {
                    for (e in mFrom.indices) beta[mFrom[e]] += mp[e] * f[mDv[e]].toDouble() * next[mTo[e]]
                } else {
                    for (e in mFrom.indices) beta[mFrom[e]] += mp[e] * next[mTo[e]]
                }
                if (k.heard) {
                    val into = pr * next[chime]
                    for (s in 0 until n) beta[s] = (1 - pr) * beta[s] + into * (f?.get(reDv[s])?.toDouble() ?: 1.0)
                }
                val top = beta.max()
                if (top > 0) for (s in 0 until n) beta[s] /= top
            }
            var total = 0.0
            val a = kept[i].alpha
            for (s in 0 until n) { gamma[s] = a[s].toDouble() * beta[s]; total += gamma[s] }
            var mean = 0.0
            var moving = 0.0
            for (s in 0 until n) {
                val g = gamma[s] / total
                mean += g * model.v[s]
                if (s >= nSt) moving += g
            }
            v[i] = mean
            stand[i] = moving < 0.5
        }
        // odometry since the first stop: no distance while standing
        val dist = DoubleArray(m)
        for (i in 1 until max(m, 1)) dist[i] = dist[i - 1] + if (stand[i - 1]) 0.0 else v[i - 1]

        // the yaw rate: the gyro's where the phone rests; elsewhere the one the train's
        // sideways acceleration implies
        val yaw = arrayOfNulls<Double>(m)
        val yawSd = DoubleArray(m) { model.stations.getValue("YAW_SD") }
        val gyro = if (options.gyroYaw) gyroYaw() else null
        for (i in 0 until m) {
            val y = gyro?.get(base + i)
            if (y != null) {
                yaw[i] = y
            } else if (options.accel) {
                seconds[base + i].yawCross?.let { yaw[i] = it; yawSd[i] = model.stations.getValue("YAW_CROSS_SD") }
            }
        }
        val heading = if (options.heading) TravelHeading.measure(seconds.subList(base, seconds.size).map { it.heading }, v, model) else null
        stationLayer.run(
            IntArray(stopTimes.size) { stopTimes[it] - base },
            StationLayer.Measured(dist, v, stand, yaw, yawSd, heading),
        )
        stationLayer.lastLeg?.let { legs.add(it) }
    }

    /**
     * The gyro's rotation rate about the vertical in every settled second (rad/s, positive
     * = turning left), per stretch of resting phone so far: about the stretch's mean
     * vertical, less its median (the gyro's bias; most track is straight). null outside
     * such stretches (features/motion.py, yaw_rate, on the seconds so far).
     */
    private fun gyroYaw(): Array<Double?> {
        val T = seconds.size
        val edge = model.motion.getValue("EDGE_S").toInt()
        val least = model.motion.getValue("MIN_STRETCH_S").toInt()
        val out = arrayOfNulls<Double>(T)
        var t = 0
        while (t < T) {
            if (seconds[t].pRest <= 0.5) { t += 1; continue }
            var end = t
            while (end < T && seconds[end].pRest > 0.5) end += 1
            val a = t + edge
            val b = end - edge
            t = end
            if (b - a < least) continue
            var g = Vec3()
            for (k in a until b) g += seconds[k].accMean
            g /= (b - a).toDouble()
            val up = -g / g.length  // accelerometer readings have iOS's sign: -1 g on the axis pointing up
            val y = DoubleArray(b - a) { seconds[a + it].gyroMean dot up }
            val s = y.sortedArray()
            val c = s.size
            val median = if (c % 2 == 1) s[c / 2] else (s[c / 2 - 1] + s[c / 2]) / 2
            for (k in a until b) out[k] = y[k - a] - median
        }
        return out
    }

    /**
     * One forward step of the HMM into the second `p` with log emissions `lb` (all but the
     * rumble's) (model/infer.py's online filter), the transition weighed by the
     * acceleration read over the step and by the rumble.
     */
    private fun advance(f: Filter, lb: DoubleArray, p: Pending): Step {
        val step = advanceFrom(f, lb, p)
        f.from = p.from
        return step
    }

    private fun advanceFrom(f: Filter, lb: DoubleArray, p: Pending): Step {
        val bBase = likelihoods(lb)
        val step = Step(bBase)
        val x = p.frame.rumbleDb.toDouble()
        val from = f.from
        if (from == null) {  // the first second: the prior times its emissions
            f.alpha = normalised(DoubleArray(n) { f.alpha[it] * bBase[it] })
            f.blind = f.alpha.copyOf()
            f.noRumble = f.alpha.copyOf()
            f.seenChime = p.anyChime
            if (f.seenChime) f.rumble?.update(x, f.noRumble, model.v)
            return step
        }
        // the rumble, about the gain offset learnt so far: on the step (AR(1) residual) or
        // on this second; nothing before the first door chime (the platform's audio is
        // forgotten then) or before the offset has locked on
        var sp = sP
        var mp = mP
        val r = f.rumble
        if (r != null) {
            if (p.anyChime && !f.seenChime) {
                f.seenChime = true
                r.forget(1.0)
            }
            if (f.seenChime && r.delta != null) {
                if (r.usesAR) {
                    r.arObs(from.rumbleDb, x)?.let { obs ->
                        step.ar = obs
                        val w = arWeighed(obs)
                        sp = w.first
                        mp = w.second
                    }
                } else {
                    r.emit(x)?.let { ll -> step.b = likelihoods(DoubleArray(n) { lb[it] + ll[it] }) }
                }
            }
        }
        val b = step.b
        val noRumble = f.noRumble
        val pr = model.p_reanchor
        val chime = model.open_chime_state
        if (!options.accel || !from.liveOK) {
            f.alpha = normalised(weighed(f.alpha, b, p.heard, null, sp, mp).first)
            if (options.accel) f.blind = normalised(weighed(f.blind, b, p.heard, null, sp, mp).first)
            learnRumble(f, noRumble, bBase, p, null)
            return step
        }
        val to = p.from
        val tracker = f.tracker ?: AlongLive(model.along, model.accel.outlier, model.accel.sd_outlier, dvs, from.accLive)
            .also { f.tracker = it }
        val D = dvs.size
        // how likely each speed change is, by this filter and by the blind one, and the
        // blind one's step
        val wm = DoubleArray(D)
        val wb = DoubleArray(D)
        val blindPre = DoubleArray(n)
        val uSt = DoubleArray(nSt)
        val vSt = DoubleArray(nSt)
        val alpha = f.alpha
        val blind = f.blind
        for (e in sFrom.indices) {
            uSt[sTo[e]] += alpha[sFrom[e]] * sp[e]
            vSt[sTo[e]] += blind[sFrom[e]] * sp[e]
        }
        for (e in mFrom.indices) {
            val j = mTo[e]
            val xb = blind[mFrom[e]] * mp[e]
            wm[mDv[e]] += alpha[mFrom[e]] * mp[e] * b[j]
            wb[mDv[e]] += xb * b[j]
            blindPre[j] += xb
        }
        for (j in 0 until nSt) blindPre[j] += vSt[j]
        val wmSt = DoubleArray(nSt) { uSt[it] * b[it] }
        val wbSt = DoubleArray(nSt) { vSt[it] * b[it] }
        if (p.heard) {
            val bc = b[chime]
            for (d in 0 until D) { wm[d] *= 1 - pr; wb[d] *= 1 - pr }
            var standM = 0.0
            var standB = 0.0
            var allB = 0.0
            for (s in 0 until n) {
                allB += blind[s]
                if (s < nSt) {
                    standM += alpha[s]; standB += blind[s]
                } else {
                    wm[reDv[s]] += pr * bc * alpha[s]
                    wb[reDv[s]] += pr * bc * blind[s]
                }
            }
            for (j in 0 until nSt) { wmSt[j] *= 1 - pr; wbSt[j] *= 1 - pr }
            wmSt[chime] += pr * standM * bc
            wbSt[chime] += pr * standB * bc
            for (j in 0 until n) blindPre[j] *= 1 - pr
            blindPre[chime] += pr * allB
        }
        val sM = wm.sum() + wmSt.sum()
        val sB = wb.sum() + wbSt.sum()
        f.blind = DoubleArray(n) { blindPre[it] * b[it] / sB }
        // The tracker learns from the speed changes on which the two filters agree: each
        // counts by the product of what the two give it, and what is left over counts as
        // nothing known. The train stands, for the zero's purposes: while a door chime
        // sounds, on the blind filter's word alone; between the chimes, where the blind
        // one believes the doors open and this one that the train stands.
        val agree = DoubleArray(D)
        var agreed = 0.0
        for (d in 0 until D) { agree[d] = (wm[d] / sM) * (wb[d] / sB); agreed += agree[d] }
        val still = (wbSt[chime] + wbSt[model.close_chime_state] + wbSt[model.open_state] * (wmSt.sum() / sM)) / sB
        var v = 0.0
        for (s in nSt until n) v += alpha[s] * model.v[s]
        val before = tracker.u
        val factor = tracker.step(
            acc = (from.accLive + to.accLive) * 0.5, turning = max(from.turning, to.turning),
            turn = turnBetween(from.liveQ, to.liveQ), v = v, w = agree, wStill = still, wNone = max(1 - agreed - still, 0.0),
            dq = if (from.resting && to.resting) to.liveQ * from.liveQ.conjugate else null, allDv = p.heard,
        )
        val y = tracker.y
        if (before.known) {
            step.reading = -(y dot before.u)
            if (v > model.along.getValue("CROSS_MIN_V")) step.yawCross = -(y.x * before.u.y - y.y * before.u.x) / v
        }
        step.factor = FloatArray(factor.size) { factor[it].toFloat() }

        // this filter's step, weighed
        val (a, jumped) = weighed(alpha, b, p.heard, factor, sp, mp)
        val total = a.sum()
        f.alpha = DoubleArray(n) { a[it] / total }
        // the belief jumped: it wasn't following the train, and so neither was the direction
        if (p.heard) tracker.forget(pr * jumped * b[chime] / total)
        learnRumble(f, noRumble, bBase, p, factor)
        return step
    }

    /**
     * The filter without the rumble takes the same step (the same weight from the
     * acceleration, if any), and the rumble's offset learns from where it then stands.
     */
    private fun learnRumble(f: Filter, prev: DoubleArray, bBase: DoubleArray, p: Pending, factor: DoubleArray?) {
        val r = f.rumble ?: return
        val (a, jumped) = weighed(prev, bBase, p.heard, factor, sP, mP)
        val total = a.sum()
        if (total <= 0) return
        f.noRumble = DoubleArray(n) { a[it] / total }
        if (p.heard) r.forget(model.p_reanchor * jumped * bBase[model.open_chime_state] / total)
        if (f.seenChime) r.update(p.frame.rumbleDb.toDouble(), f.noRumble, model.v)
    }

    /**
     * The transition's probabilities, between standing states and the rest, each weighed by
     * the rumble's AR(1) observation on the step (not the re-anchor's).
     */
    private fun arWeighed(obs: RumbleLive.Obs): Pair<DoubleArray, DoubleArray> {
        val af = DoubleArray(dmus.size) { rumble!!.factor(obs, dmus[it]) }
        return DoubleArray(sP.size) { sP[it] * af[sDmu[it]] } to DoubleArray(mP.size) { mP[it] * af[mDmu[it]] }
    }

    /**
     * One step: alpha through the transition (probabilities `sp`, `mp`), each speed change
     * weighed by `factor` (null: not weighed), with the re-anchor if a chime is `heard`;
     * times the emissions `b` (not normalised). Also: how much of it re-anchored from a
     * speed no train stops from (before the emissions).
     */
    private fun weighed(
        alpha: DoubleArray, b: DoubleArray, heard: Boolean, factor: DoubleArray?, sp: DoubleArray, mp: DoubleArray,
    ): Pair<DoubleArray, Double> {
        val a = DoubleArray(n)
        val stay = factor?.get(dv0) ?: 1.0
        for (e in sFrom.indices) a[sTo[e]] += stay * alpha[sFrom[e]] * sp[e]
        if (factor != null) {
            for (e in mFrom.indices) a[mTo[e]] += factor[mDv[e]] * alpha[mFrom[e]] * mp[e]
        } else {
            for (e in mFrom.indices) a[mTo[e]] += alpha[mFrom[e]] * mp[e]
        }
        var jumped = 0.0
        if (heard) {
            val pr = model.p_reanchor
            var into = 0.0
            for (s in 0 until n) {
                val x = alpha[s] * (factor?.get(reDv[s]) ?: 1.0)
                into += x
                if (jump[s]) jumped += x
            }
            for (j in 0 until n) a[j] *= 1 - pr
            a[model.open_chime_state] += pr * into
        }
        for (j in 0 until n) a[j] *= b[j]
        return a to jumped
    }

    /** Emission likelihoods from log emissions, scaled to a maximum of 1. */
    private fun likelihoods(lb: DoubleArray): DoubleArray {
        val top = lb.max()
        return DoubleArray(lb.size) { exp(lb[it] - top) }
    }

    private fun normalised(x: DoubleArray): DoubleArray {
        val total = x.sum()
        return if (total > 0) DoubleArray(x.size) { x[it] / total } else model.prior.copyOf()
    }

    /**
     * The distance a second at this belief adds to a leg: its mean speed, or none if the
     * train is more likely standing.
     */
    private fun travelled(alpha: DoubleArray): Double {
        var moving = 0.0
        var mean = 0.0
        for (k in nSt until n) { moving += alpha[k]; mean += alpha[k] * model.v[k] }
        return if (moving < 0.5) 0.0 else mean
    }

    private fun summarise(alpha: DoubleArray, second: Int): Belief {
        val b = Belief(second = second)
        var m2 = 0.0
        b.modeP = DoubleArray(6)
        b.regimeP = DoubleArray(nR)
        b.speedHist = FloatArray(ceil(model.v.max()).toInt() + 1)
        var mean = 0.0
        for (k in 0 until n) {
            mean += alpha[k] * model.v[k]
            m2 += alpha[k] * model.v[k] * model.v[k]
            b.modeP[model.mode[k]] += alpha[k]
            if (k >= nSt) {
                b.speedHist[model.v[k].toInt()] += alpha[k].toFloat()
                b.regimeP[(k - nSt) / nV] += alpha[k]
            }
        }
        b.speedMean = mean
        b.speedSd = kotlin.math.sqrt(max(m2 - mean * mean, 0.0))
        b.pStanding = 1 - b.modeP[0]
        if (b.modeP[0] > 0) for (r in 0 until nR) b.regimeP[r] /= b.modeP[0]
        return b
    }

    /**
     * Which trip this is ([RideTimetable.trip]), from the stops in the most likely explanation
     * and when their doors closed, once the position is confident.
     */
    private fun trip(b: Belief): Pair<Belief.Trip, List<Belief.Scheduled>> {
        val timetable = timetable
        if (timetable == null || timetable.trips.isEmpty()) return Belief.Trip.Missing to emptyList()
        val place = b.place
        if (place == null || place.confidence <= 0.9) return Belief.Trip.NotYetKnown to emptyList()
        if (timetable.onlyUnknown(stationLayer.patternP)) return Belief.Trip.UnknownPattern to emptyList()
        val stations = model.track.stations
        val stops = b.stopLog.mapNotNull { s ->
            val name = s.station ?: return@mapNotNull null
            val i = stations.indexOf(name).takeIf { it >= 0 } ?: return@mapNotNull null
            val closed = s.closed ?: return@mapNotNull null
            RideTimetable.Closed(i, timetable.started + closed)
        }
        val trip = timetable.trip(stationLayer.patternP, stops) ?: return Belief.Trip.NoneFits to emptyList()
        return Belief.Trip.Named(trip.name) to trip.stops.indices.map { Belief.Scheduled(stations[trip.stops[it]], trip.departures[it]) }
    }

    /** The stops so far, with the door chimes heard around each and its station. */
    private fun stopLog(): List<Belief.Stop> {
        val names = stationLayer.pathNames()
        return stopTimes.indices.map { k ->
            val lo = stopStood[k] - 5
            val hi = if (k + 1 < stopTimes.size) stopStood[k + 1] - 5 else Int.MAX_VALUE
            val opened = openEdges.firstOrNull { it >= lo && it < hi }
            val closed = closeEdges.firstOrNull { it >= (opened ?: lo) && it < hi }
            Belief.Stop(stopTimes[k], stopStood[k], opened, closed, if (k < names.size) names[k] else null)
        }
    }

    /**
     * Adds log p(line spectrum | speed) - log p(no lines) to the moving states (every
     * regime alike), scaled so that it says which speed, never whether moving. Returns it
     * per speed.
     */
    private fun addComb(c: Model.Comb, spec: FloatArray, lb: DoubleArray): DoubleArray {
        val ll = DoubleArray(nV)
        /** The spectrum max-pooled over `extra` more bins each side (into `into`). */
        fun pooled(extra: Int, into: FloatArray): FloatArray {
            if (extra <= 0) return spec
            Filters.maximum(spec, 2 * extra + 1, into)
            return into
        }
        /** Which prominence bin `z` is in (numpy's digitize). */
        fun bin(z: Float, edges: DoubleArray): Int {
            var k = 0
            while (k < edges.size && z.toDouble() >= edges[k]) k += 1
            return k
        }
        val buffer = FloatArray(spec.size)
        for (p in c.partials) {
            val s = pooled(p.extra, buffer)
            for (v in 0 until nV) if (p.bin[v] >= 0) ll[v] += p.table[p.band[v]][bin(s[p.bin[v]], c.z_edges)]
        }
        c.joints?.let { joints ->  // two lines that collide, scored together
            val buffer2 = FloatArray(spec.size)
            for (j in joints) {
                val s1 = pooled(j.extra1, buffer)
                val s2 = pooled(j.extra2, buffer2)
                for (v in 0 until nV) {
                    if (j.bin1[v] < 0 || j.bin2[v] < 0) continue
                    ll[v] += j.table[j.band[v]][bin(s1[j.bin1[v]], j.z_edges)][bin(s2[j.bin2[v]], j.z_edges)]
                }
            }
        }
        val top = ll.max()
        var mean = 0.0
        for (v in 0 until nV) mean += exp(ll[v] - top)
        val norm = top + ln(mean / nV)
        for (v in 0 until nV) {
            ll[v] -= norm
            for (r in 0 until nR) lb[nSt + r * nV + v] += ll[v]
        }
        return ll
    }

    /** How well a line-spectrum likelihood (per speed) backs speed `v`: its best value within 1 m/s. */
    private fun evidence(rel: DoubleArray, v: Double): Double {
        val k = roundHalfAway(v / model.dv).toInt() - 1
        val r = (1 / model.dv).toInt()
        var best = Double.NEGATIVE_INFINITY
        for (i in max(k - r, 0)..min(max(k + r, 0), nV - 1)) best = max(best, rel[i])
        return best
    }

    private fun addLevel(q: Model.Level, x: Double, lb: DoubleArray) {
        for (k in 0 until n) {
            val z = (x - q.mu[k]) / q.sd
            lb[k] += q.weight * ln((1 - model.level_outlier) * exp(-0.5 * z * z) + model.level_outlier * model.level_floor)
        }
    }
}

/**
 * Takes the steady lines out of a line spectrum (features/comb.py, subtract_background):
 * per bin, the excess power over the floor less its mean or a percentile over a window of
 * earlier seconds, clipped at 0. Feed it every second's spectrum, in order.
 */
class SteadyLines {
    private val past = ArrayList<FloatArray>()  // excess power of the recent seconds, oldest first
    private var count = 0  // seconds seen

    fun removeSteady(spec: FloatArray, s: Model.Steady): FloatArray {
        val e = FloatArray(spec.size) { max(10f.pow(spec[it] / 10) - 1, 0f) }
        // the background of second t is seconds [hi - window, hi), hi = t - gap + 1
        val t = count
        val hi = max(t - s.gap + 1, 0)
        val lo = max(hi - s.window, 0)
        val out = spec.copyOf()
        if (hi > 0) {
            val rows = past.subList(past.size - (t - lo), past.size - (t - hi))
            val m = rows.size
            val col = FloatArray(m)
            val q = s.percentile
            for (k in e.indices) {
                val bg: Double
                if (q != null) {
                    for ((i, r) in rows.withIndex()) col[i] = r[k]
                    col.sort()
                    val pos = q / 100 * (m - 1).toDouble()
                    val i = pos.toInt()
                    val frac = (pos - i).toFloat()
                    bg = (if (i + 1 < m) col[i] + (col[i + 1] - col[i]) * frac else col[i]).toDouble()
                } else {
                    var sum = 0.0
                    for (r in rows) sum += r[k].toDouble()
                    bg = sum / m
                }
                out[k] = (10 * log10(1 + max(e[k].toDouble() - bg, 0.0))).toFloat()
            }
        } else {
            for (k in e.indices) out[k] = (10 * log10(1 + e[k].toDouble())).toFloat()
        }
        past.add(e)
        if (past.size > s.window + s.gap) past.removeAt(0)
        count += 1
        return out
    }
}
