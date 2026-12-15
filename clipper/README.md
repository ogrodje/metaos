# clipper

MetaOS's clips of episodes, for Shorts, Reels, TikTok and LinkedIn: a port to Kotlin of Frenk Dragar's
[podcast-clipper](https://github.com/frenkd/podcast-clipper) (MIT; NOTICE has its licence and what else is in here). A
service of its own, so ffmpeg's and OpenCV's appetite for CPU and memory stays out of MetaOS.

Kotlin and Spring Boot like MetaOS, with ffmpeg, OpenCV (openpnp's build, YuNet for faces) and Java2D; a Gradle build of
its own (`./gradlew -p clipper ...`).

## How it works

- It's a Temporal worker on task queue `clipper` (`Activities.kt`), with two activities. MetaOS has the same interface
  by the same name (`Clipper.kt`, `ClipRender.kt`), with its own types of the same shape (`Model.kt`), so changing one
  is changing both. It reads the source through a URL MetaOS signs, sends what it makes to resumable uploads MetaOS
  started (`Transfers.kt`), and keeps nothing: no database, no API but its probes.
  - `AnalyseCameras`, once a video: its camera angles, who sits where in each, and which of the transcript's speakers
    each seat is, with a contact sheet for a person to check (`Cameras.kt`, angles.py's).
  - `RenderClip`: a clip in one or more formats, a preview or a final (`Engine.kt`).
- One at a time (`CLIPPER_AT_ONCE`), as a render takes all the pod's CPUs; more pods for more at once. Each works in a
  folder of its own in `/scratch`, deleted when it's done.
- Its progress, `RenderProgress` (percent and stage), is its heartbeat, sent as it changes and every few seconds, which
  Temporal's SDK passes on every 10 s at most (`heartbeatsOften`); a heartbeat is also how it hears it's cancelled,
  when it kills ffmpeg and stops.
- What it was given that it won't do (a format, style or quality it doesn't know, pieces out of order, a source without
  sound, a clip over 5 minutes, an upload Cloud Storage refuses) fails for good, as `ClipperRefused`; anything else (a
  source or upload that broke off, ffmpeg failing) fails so MetaOS may try again.
- As the pod stops it finishes what it has, up to 15 minutes (`finishWork`), as k8s's grace period.

### A render

1. **The cut.** The spec's pieces, made tight (`Edit.kt`, words.py's `tight`): the words in them, pauses longer than
   `tight` cut out, a lone filler (*ja*, *no*, *pol*) dropped, each piece padded by 0.1 s, and the last held up to a
   second after its last word so the payoff lands.
2. **The source.** The stretches the pieces are in, copied to scratch as they are, no decoding (`Source.kt`); then one
   decode of them finds every frame's fingerprint (a 64 x 36 thumbnail's edges, `Shots.kt`) and the faces six times a
   second (YuNet at 960 px wide, `Faces.kt`), as ffmpeg sends them.
3. **The plan** (`Framing.kt`): camera cuts where the fingerprint jumps, each shot told to its angle by the analysis'
   signatures; who it shows is whoever speaks (or the spec's `focus` or `who`), in their seat, else the largest face; a
   shot too short to read is held from the one beside it. One steady crop per shot and format (video.py's), the face
   at the format's point, pushed in on a small face up to 1.8 x.
4. **The overlays** (`Overlays.kt`, `overlay/`), drawn once for each state with Java2D into PNGs: the headline (whole
   from the first frame, which is the cover, until 2.6 s; wide above the head, else narrowed off the apps' rail), the
   captions a word at a time (CHILL's clean, BOLD's in boxes and capitals), BOLD's sticker beside the face when its
   word is said, and the end card (the logo, the episode's title and code, ogrodje.si) over the last frame, 1.8 s.
5. **One ffmpeg** for every format: each segment trimmed, cropped and scaled per format, the segments joined, pushed
   in slowly (`perspective`, 1.0 to 1.08 for CHILL, 1.02 to 1.1 for BOLD), the last frame held under the end card, the
   overlays laid over; the pieces' sound joined with 8 ms fades at each cut, levelled to -14 LUFS (`loudnorm`). x264,
   AAC, faststart. Finals 1080 x 1920 and 1080 x 1080 at 30 fps, crf 18; previews half size at 15 fps, under 10 MB,
   with a 4 x 3 grid of the clip and its cover.
6. **The checks** (`Checks.kt`, qa.py's and safezones.py's), per format: an overlay over the face (ISSUE), at the
   screen's edge (ISSUE), under an app's buttons (NOTE), two on each other (ISSUE), a picture held while someone talks
   (FROZEN, ISSUE), a cut that barely moves the crop (CROP JUMP), one enlarged so much it looks soft (SOFT), no face
   found or no camera analysis (NOTE).

### Where it differs from podcast-clipper

- A clip's frames are never drawn in Python one by one: Kotlin plans, ffmpeg does every pixel in one graph, and the
  overlays are pictures of their states, so a minute's preview takes seconds.
- A seat far back in a wide shot is kept, though soft at 96 x 96 because it's small (angles.py dropped any face a
  quarter as sharp as the sharpest; now only one about as big). A seat matched again by look is first cleared, so two
  can't keep one speaker. An angle seen in one frame has its seats too.
- No music or sound effects; square's safe zones are this port's own, as podcast-clipper had none.

## Running it

```bash
./gradlew -p clipper test     # ffmpeg and ffprobe from devenv (FFMPEG, FFPROBE); without them, those tests skip
./gradlew -p clipper test -Pgolden   # writes the overlays' golden images again (src/test/resources/golden)
./gradlew -p clipper bootRun  # the worker, with TEMPORAL_ADDRESS=localhost:7233 (compose's Temporal)

# A clip from a video on disk or an https URL, without Temporal or a bucket: words.json the transcript's words
# ([{start, end, text, speaker}], source seconds), spec.json a ClipSpec; into out/, with result.json and the checks
./gradlew -p clipper render --args='/path/video.mp4 words.json spec.json out PREVIEW [--angles angles.json] [--episode episode.json] [--threads 2] [--ffmpeg path]'
# A video's camera analysis, from its speakers' turns ([{speaker, start, end}]): out/angles.json and out/sheet.jpg
./gradlew -p clipper render --args='analyse /path/video.mp4 turns.json out'
```

The image: `./gradlew -p clipper bootJar`, then `docker build -f docker/clipper.Dockerfile .` (linux/amd64; OpenCV's
natives in the jar are Linux x86_64's only). In k8s it's `k8s/base/deployment-clipper.yaml`.

## Phase 0: what was measured

On a minute of S05E08 (100 s of its full video, 1920 x 1080, three cameras), never committed.

**Overlays: Java2D, not Skia.** Each part drawn by both (`src/spike`, `./gradlew -p clipper overlays`) looks the same
once Java2D draws a turned or scaled picture with a transparent margin round it. Java2D drew a minute's states (200
captions, a headline, 54 sticker and 26 end card frames) in 2.0 s, Skia (Skiko 0.156) in 27.9 s, of which PNGs 0.8 s
each: Skia shapes a line in ~12 ms on macOS (~3 ms on Linux), Java2D in microseconds. And Skiko's Linux natives need
libGL and libX11, which distroless hasn't. Java2D fills glyphs' outlines with its own rasteriser, so the golden images
agree on every platform.

**Renders** of 60 s (62.3 s with the end card), CHILL, with the camera analysis:

|                                             | preview | final  |
|---------------------------------------------|---------|--------|
| M3 Pro, all 12 cores: vertical              | 10.4 s  | 25.7 s |
| square                                      | 9.8 s   | 18.1 s |
| both at once                                | 12.7 s  | 37.3 s |
| M3 Pro, ffmpeg's threads at 2: vertical     | 12.0 s  | 63.7 s |
| both                                        | 14.3 s  | 66.5 s |
| the image, 2 CPUs and 3 GB, amd64 emulated: both | 97.6 s, peak 911 MiB | 589 s, peak 2.6 GiB |

BOLD takes as long as CHILL. A preview is 8.1 MB (vertical) and 6.3 MB (square); a final 44 MB and 27 MB. The encoder
is most of a final: x264's medium preset at 1080 x 1920 is 25 s a minute on two threads, the push-in 8 s.

**The camera analysis** of those 100 s: 10.5 s natively, 63 s in the image, peak 740 MiB. Three angles (a wide shot of
all three, and a close-up each of two), and every seat matched to the right speaker, but for the wide shot's third
person, who doesn't speak in it, left unmatched: on so little video the wide shot has 11 moments to judge by, and in
the image its mouths moved differently enough that the man in white got speaker 1 (marked as a guess). A whole episode
has a few hundred.

The image's numbers are amd64 emulated on an arm64 Mac, some nine times slower than the same work natively, so only its
memory says much.

**For k8s:** a render's memory is mostly ffmpeg's: natively, its encode of a final in both formats peaks at 1.26 GiB
(one format 0.82 GiB, a preview 0.31 GiB), beside the JVM's heap, at most a quarter of the limit. In the image Docker
counted 2.6 GiB at the most, its page cache with it, so 3 GiB holds a final in two formats with little to spare.
2 CPUs make a minute's final in a minute or two and a preview in seconds, natively; requests of 1 CPU and 2 GiB,
limits of 2 CPUs and 4 GiB, and 20 GiB of scratch.
