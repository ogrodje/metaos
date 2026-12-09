# Artwork experiments

Drafts of an episode's pictures (its web picture, thumbnails and cover) with Google's Nano Banana, to see whether they
can stand in for, or start, what the designer makes. Local only: nothing here runs in MetaOS, and it changes nothing
in it. You upload what you like by hand, with Upload artwork on the episode's page.

```bash
just artwork S05E11 --photo ~/frames/ana-1.png --photo ~/frames/ana-2.png
just artwork S05E11 --kinds thumb --text "Ana Novak: Rust v produkciji" --variants 3
just artwork --title "Ana Novak: Rust v produkciji" --guest "Ana Novak" --photo ana.jpg   # MetaOS hasn't got it
just artwork S05E11 --dry-run                                                             # the prompts, free
just artwork --help
```

(`node artwork/generate.ts ...` where there's no `just`; Node 23.6 or later, which runs TypeScript as it is.)

## How it works

Ogrodje's artwork is real frames of the recording, the guest cut out over a big graphic (the yellow OGRODJE wordmark,
or the pink brackets), graded pink, with grain; the thumbnail is the web picture with the title on it, and the cover a
square of the same with the guest's name. So the script does it in that order, for each variant:

1. **Web picture** (16:9, no text): from the photos of the guests and the latest released episodes' web pictures, as
   the style.
2. **Thumbnails** (16:9): the web picture with the title on it; A with the title (or `--text`), and B and C with
   titles B and C where the episode has them (they need `METAOS_TOKEN`).
3. **Cover** (1:1): the web picture made square, with the guest's name.

It asks MetaOS's GraphQL (`--api`, production by default) for the episode and for the latest released episodes'
pictures, which the model is shown as the style (`--refs`, 4). An episode that isn't released yet needs a token: copy
yours from the Usage page and `export METAOS_TOKEN=...` (it lasts 5 minutes, which is enough, as it's used first).

The pictures come from OpenRouter's Image API (`OPENROUTER_API_KEY`, which devenv loads), by default
`google/gemini-nano-banana-3`; `--model google/gemini-3-pro-image` is Nano Banana Pro, `google/gemini-3.1-flash-image`
Nano Banana 2, cheaper. A variant of all three cost $0.32 at 2K and 4K (December 2026): about $0.08 a 16:9 picture
and $0.15 a cover.

They're saved in `artwork/out/<code>/<time>/` (ignored by git): `raw-*` as the model made them, with what it was asked
(`raw-*.json`), and on macOS a copy of MetaOS's exact size (1920 × 1080, 3000 × 3000, scaled and cropped in the middle
with `sips`), named as Upload artwork places them (`S05E11-thumb1-v2.png` is thumbnail A, `-web` the web picture,
`-cover` the cover). Elsewhere, resize them yourself.

## What helps

- **Photos of the guests**, `--photo`: frames of the recording, sharp, the guest from the chest up, as the designer
  takes them. Without them it uses their avatars in MetaOS, which are small; with neither it makes people up.
- **Several variants**, `--variants 3`, and picking: each is a few cents.
- **A note**, `--note "the pink brackets, not the wordmark"`, for what the prompt doesn't say.
- **Check the text** letter for letter (č, š, ž, ć) before uploading: the model is good at it, not perfect.

Guests' photos go to OpenRouter and Google. Before this is more than an experiment, ask guests whether they mind, and
say so in the privacy policy (`/zasebnost`).
