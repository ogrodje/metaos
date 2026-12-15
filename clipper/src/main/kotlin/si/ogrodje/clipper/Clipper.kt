package si.ogrodje.clipper

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * MetaOS's clipper, ported from Frenk Dragar's podcast-clipper (MIT; see NOTICE): a Temporal worker of its own, apart
 * from MetaOS, on task queue [CLIPPER_QUEUE], with ffmpeg and OpenCV. MetaOS asks it to look at an episode's video once
 * (its camera angles, who sits where) and to render clips of it, previews and finals, which it sends back to MetaOS's
 * bucket.
 */
@SpringBootApplication
class Clipper

fun main(args: Array<String>) {
    runApplication<Clipper>(*args)
}
