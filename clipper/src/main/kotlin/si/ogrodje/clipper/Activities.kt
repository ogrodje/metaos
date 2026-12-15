package si.ogrodje.clipper

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import io.temporal.activity.Activity
import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod
import io.temporal.client.ActivityCompletionException
import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.failure.ApplicationFailure
import io.temporal.spring.boot.WorkerOptionsCustomizer
import io.temporal.worker.WorkerFactory
import io.temporal.worker.WorkerOptions
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The task queue the clipper works on: MetaOS's clips' workflows (ClipRender.kt in MetaOS) */
const val CLIPPER_QUEUE = "clipper"

/** The failure type of what the clipper won't do with what it was given, which MetaOS doesn't try again */
const val CLIPPER_REFUSED = "ClipperRefused"

/** How often the work's progress goes to Temporal, at most: MetaOS's heartbeat timeout is 2 minutes */
private val BEAT = Duration.ofSeconds(5)

/**
 * The clipper's activities: MetaOS has the same interface, by the same name, with its own types of the same shape. It
 * reads the source through a URL MetaOS signs and sends what it makes to the uploads MetaOS started; it knows nothing
 * else, and MetaOS keeps what it made.
 */
@ActivityInterface
interface ClipperActivities {
    @ActivityMethod(name = "AnalyseCameras")
    fun analyseCameras(request: CameraAnalysisRequest): CameraAnalysisResult

    @ActivityMethod(name = "RenderClip")
    fun render(request: RenderRequest): RenderResult
}

/**
 * Each in a folder of its own in [scratch], deleted when it's done, with its progress sent as the activity's heartbeat
 * every few seconds, which is also how it hears it was cancelled: then ffmpeg is killed and it stops. What it was given
 * that it won't do fails for good ([CLIPPER_REFUSED]); anything else (a source or upload that broke off, ffmpeg
 * failing) fails so MetaOS may try again.
 */
@Component("clipperActivities")
class ClipperActivitiesImpl(
    @Value("\${clipper.ffmpeg}") ffmpeg: String,
    @Value("\${clipper.ffprobe}") ffprobe: String,
    @Value("\${clipper.scratch}") private val scratch: File,
    @Value("\${clipper.threads:}") threads: Int?,
) : ClipperActivities {
    private val log = LoggerFactory.getLogger(javaClass)
    // ffmpeg's encoders and filters would size themselves to the node's CPUs, not the pod's limit, which the JVM sees
    private val tools = Tools(ffmpeg, ffprobe, threads ?: Runtime.getRuntime().availableProcessors())
    private val transfers = Transfers()

    override fun analyseCameras(request: CameraAnalysisRequest): CameraAnalysisResult = working("media ${request.mediaId}") { work, dir ->
        val sheet = File(dir, "sheet.jpg")
        val result = Cameras(tools, transfers, threads = tools.threads ?: 2).analyse(request, File(dir, "work"), sheet, work)
        work.progress(95, "UPLOADING")
        transfers.upload(request.sheet, sheet, work)
        work.progress(100, "DONE")
        log.info("Media {}: {} angles, {} seats", request.mediaId, result.angles.size, result.angles.sumOf { it.seats.size })
        result
    }

    override fun render(request: RenderRequest): RenderResult = working("clip ${request.clipId} (${request.quality})") { work, dir ->
        val (duration, made) = Engine(tools).render(request, dir, work)
        val formats = made.mapIndexed { i, m ->
            val out = request.outputs.first { Format.of(it.format) == m.format }
            transfers.upload(out.video, m.video, work)
            m.grid?.let { file -> out.grid?.let { transfers.upload(it, file, work) } }
            m.cover?.let { file -> out.cover?.let { transfers.upload(it, file, work) } }
            work.progress(92 + 8 * (i + 1) / made.size)
            FormatResult(m.format.name, m.width, m.height, m.video.length(), m.checks)
        }
        work.progress(100, "DONE")
        log.info("Clip {}: {} s, {}", request.clipId, "%.1f".f(duration),
            formats.joinToString { "${it.format} %.1f MB, %d checks".f(it.size / 1e6, it.checks.size) })
        RenderResult(duration, formats)
    }

    /**
     * Runs [body] in a scratch folder of its own, beating its heart from another thread meanwhile, and turns what it
     * throws into Temporal's failures.
     */
    private fun <T> working(what: String, body: (Work, File) -> T): T {
        val context = Activity.getExecutionContext()
        val info = context.info
        val dir = File(scratch, "${info.activityId}-${info.attempt}-${System.nanoTime()}").apply { mkdirs() }
        var cancelled: ActivityCompletionException? = null
        val work = Work()
        // every few seconds, well within its timeout (MetaOS's is 2 minutes)
        val every = info.heartbeatTimeout.takeIf { !it.isZero }?.dividedBy(3)?.coerceAtMost(BEAT) ?: BEAT
        val done = CountDownLatch(1)
        val beat = Thread.ofVirtual().name("heartbeat ${info.activityId}").start {
            try {
                var said: RenderProgress? = null
                var at = 0L
                while (true) {
                    // as it changes, and every few seconds anyway: Temporal's SDK sends the latest every 10 s
                    val now = RenderProgress(work.percent, work.stage)
                    if (now != said || System.nanoTime() - at > every.toNanos()) {
                        context.heartbeat(now)
                        said = now
                        at = System.nanoTime()
                    }
                    // stopped by [done], not interrupted, which would break off a heartbeat on its way
                    if (done.await(every.coerceAtMost(Duration.ofSeconds(1)).toMillis(), TimeUnit.MILLISECONDS)) break
                }
            } catch (_: InterruptedException) {
            } catch (e: ActivityCompletionException) {
                // cancelled, or no longer this worker's (timed out, the workflow gone): stop
                cancelled = e
                work.cancel()
            }
        }
        val started = System.nanoTime()
        try {
            log.info("Starting {} (try {})", what, info.attempt)
            val result = body(work, dir)
            done.countDown()
            beat.join(5000)
            runCatching { context.heartbeat(RenderProgress(work.percent, work.stage)) }
            log.info("Done with {} in {} s", what, "%.1f".f((System.nanoTime() - started) / 1e9))
            return result
        } catch (e: Exception) {
            cancelled?.let {
                log.info("Stopped {}: {}", what, it.javaClass.simpleName)
                throw it
            }
            val final = e is ClipperRefused || e is IllegalArgumentException
            log.warn("{} failed{}: {}", what.replaceFirstChar { it.uppercase() }, if (final) "" else ", to try again", e.message, e.takeUnless { final })
            val message = e.message ?: e.javaClass.simpleName
            throw if (final) ApplicationFailure.newNonRetryableFailure(message, CLIPPER_REFUSED)
            else ApplicationFailure.newFailureWithCause(message, e.javaClass.simpleName, e)
        } finally {
            done.countDown()
            beat.join(5000)
            dir.deleteRecursively()
        }
    }
}

@Configuration
class WorkflowsConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    // Activities' arguments are Kotlin data classes, which Jackson 2's Kotlin module constructs, with instants as
    // ISO 8601; as MetaOS's converter, but for a field it doesn't know, which it leaves: MetaOS may send one before
    // the clipper's deployed with it
    @Bean
    fun temporalDataConverter(): DataConverter = DefaultDataConverter.newDefaultInstance().withPayloadConverterOverrides(
        JacksonJsonPayloadConverter(
            JacksonJsonPayloadConverter.newDefaultObjectMapper().registerModule(KotlinModule.Builder().build()).registerModule(JavaTimeModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        )
    )

    // Temporal's SDK sends heartbeats every 0.8 of their timeout, up to a minute: MetaOS shows a render's progress, so
    // every 10 s
    @Bean
    fun heartbeatsOften(): WorkerOptionsCustomizer = object : WorkerOptionsCustomizer {
        override fun customize(optionsBuilder: WorkerOptions.Builder, workerName: String, taskQueue: String): WorkerOptions.Builder =
            optionsBuilder.setMaxHeartbeatThrottleInterval(Duration.ofSeconds(10)).setDefaultHeartbeatThrottleInterval(Duration.ofSeconds(10))
    }

    /**
     * The worker stops asking for work as the pod stops, and finishes what it has, up to 15 minutes, a final's render
     * (k8s's grace period is as long): Temporal's starter only shuts the worker down, which would leave a render to
     * die with the JVM and start over on another pod.
     */
    @EventListener(ContextClosedEvent::class)
    fun finishWork(event: ContextClosedEvent) {
        val factory = event.applicationContext.getBeanProvider(WorkerFactory::class.java).ifAvailable ?: return
        if (factory.isShutdown || !factory.isStarted) return
        log.info("Stopping: finishing what's started, up to 15 minutes")
        factory.shutdown()
        factory.awaitTermination(15, TimeUnit.MINUTES)
        if (!factory.isTerminated) log.warn("Stopped with work unfinished")
    }
}
