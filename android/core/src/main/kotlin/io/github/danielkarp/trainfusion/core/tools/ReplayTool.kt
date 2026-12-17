package io.github.danielkarp.trainfusion.core.tools

import io.github.danielkarp.trainfusion.core.inference.AudioReader
import io.github.danielkarp.trainfusion.core.inference.InferenceEngine
import io.github.danielkarp.trainfusion.core.inference.Model
import io.github.danielkarp.trainfusion.core.inference.Replay
import io.github.danielkarp.trainfusion.core.inference.ReplayControl
import io.github.danielkarp.trainfusion.core.inference.ReplayDump
import io.github.danielkarp.trainfusion.core.inference.SampleRide
import io.github.danielkarp.trainfusion.core.inference.Schedule
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.system.exitProcess

/**
 * Replays recordings through the Kotlin port of the model on a laptop, flat out, and writes
 * the same dump the app writes with `-dump` (<id>.jsonl, <id>.tone.f32, <id>.accel.f32), for
 * `python -m app.compare` (android/README.md, "Checking the model's port"). Needs ffmpeg.
 * The Android counterpart of ios/replay-cli.
 *
 *   ./gradlew :core:replay --args="[-causal | -exact] <recording dir | sample> <output folder>"
 *
 * The timetable is gtfs.json beside model.json, as in the app; without it, no stop patterns.
 */
fun main(args: Array<String>) {
    val options = when {
        "-exact" in args -> InferenceEngine.Options.exact
        "-causal" in args -> InferenceEngine.Options.causal
        else -> InferenceEngine.Options()
    }
    val rest = args.filter { it != "-exact" && it != "-causal" }
    if (rest.size != 2) {
        System.err.println("usage: replay [-causal | -exact] <recording dir | sample> <output folder>")
        exitProcess(2)
    }
    val modelFile = File(System.getProperty("model.json") ?: "../ios/TrainRecorder/model.json")
    val model = Model.load(modelFile)
    val schedule = File(modelFile.parentFile, "gtfs.json").takeIf { it.exists() }?.let { Schedule.load(it) }
    val dir = File(rest[0])
    val started = System.nanoTime()
    val seconds = replayToFolder(dir, model, schedule, options, File(rest[1]))
    // (no ids here: a recording's is when the ride was)
    println("replayed $seconds s of recording in %.1f s".format((System.nanoTime() - started) / 1e9))
}

/**
 * Replays `dir` (or the sample ride, for "sample") to its end as fast as it goes, dumping every
 * second into `folder` as <dir's name>. Returns the seconds replayed.
 */
fun replayToFolder(dir: File, model: Model, schedule: Schedule?, options: InferenceEngine.Options, folder: File): Int {
    class Done : Exception()
    var last = 0
    val source = if (dir.path == "sample") SampleRide(model) else Replay.source(dir, model) { FfmpegAudioReader(it) }
    ReplayDump(folder, dir.name).use { dump ->
        runBlocking {
            val control = ReplayControl().apply { speed = null }
            try {
                Replay.run(source, model, control, options, schedule, dump) { update ->
                    last = update.second
                    if (update.atEnd) throw Done()
                }
            } catch (_: Done) {
            }
        }
    }
    return last
}

/** A recording's audio decoded by ffmpeg (which honours the .m4a's edit list) to 48 kHz mono floats. */
class FfmpegAudioReader(file: File) : AudioReader {
    private val process = ProcessBuilder(
        "ffmpeg", "-loglevel", "error", "-i", file.path, "-f", "f32le", "-ac", "1", "-ar", "48000", "-",
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val input: InputStream = DataInputStream(process.inputStream.buffered(1 shl 16))
    private val bytes = ByteArray(4 * 48000)

    override val sampleRate = 48000

    override fun read(buf: FloatArray, frames: Int): Int {
        val want = minOf(frames, buf.size, 48000) * 4
        var got = 0
        while (got < want) {
            val k = try { input.read(bytes, got, want - got) } catch (_: EOFException) { -1 }
            if (k < 0) break
            got += k
        }
        val n = got / 4
        ByteBuffer.wrap(bytes, 0, n * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(buf, 0, n)
        return n
    }

    override fun close() {
        process.destroy()
    }
}
