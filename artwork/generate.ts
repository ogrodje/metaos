// Episode artwork drafts with Google's Nano Banana, through OpenRouter's Image API, for local experiments
// (artwork/README.md). Node runs it as it is (type stripping): no dependencies, no build.
//
//   node artwork/generate.ts S05E11 --photo frame1.png --photo frame2.png
//   node artwork/generate.ts --title "Ana Novak: Rust v produkciji" --guest "Ana Novak" --photo ana.jpg

import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { basename, extname, join } from 'node:path'
import { parseArgs } from 'node:util'

const HELP = `Usage: node artwork/generate.ts [episode code or ID] [options]

Drafts an episode's web picture, thumbnail(s) and cover in Ogrodje's style, from photos of its guests and the
latest released episodes' artwork, with Google's Nano Banana through OpenRouter (OPENROUTER_API_KEY).

  --photo <file>        a photo of the guest(s), e.g. a frame of the recording; repeat for more. Without one,
                        their avatars in MetaOS, which are small and look worse
  --kinds <list>        what to make, of web, thumb and cover (default: all three). thumb is A, and B and C
                        where the episode has titles B and C; with web, they're made from the web picture
  --variants <n>        how many of each (default 2)
  --text <text>         the thumbnail's text, instead of the episode's title
  --title <text>        the episode's title, when MetaOS hasn't got the episode (or you'd rather another)
  --title-b, --title-c  its titles B and C, as --title, for thumbnails B and C
  --guest <name>        a guest's name, as --title; repeat for more
  --note <text>         anything else for the model, e.g. "use the pink brackets, not the wordmark"
  --refs <n>            how many released episodes' artwork to show as the style (default 4)
  --model <id>          OpenRouter's model (default google/gemini-nano-banana-3; also google/gemini-3-pro-image,
                        Nano Banana Pro, and google/gemini-3.1-flash-image, Nano Banana 2, cheaper)
  --resolution <tier>   1K, 2K or 4K (default 2K for 16:9, 4K for the square cover)
  --api <url>           MetaOS's GraphQL (default https://ogrodje.si/graphql). METAOS_TOKEN, a token copied
                        from the Usage page, gets episodes that aren't released yet, and titles B and C
  --out <dir>           where to save (default artwork/out)
  --dry-run             say what it would ask for, without asking (and paying)
`

const { values: args, positionals } = parseArgs({
  allowPositionals: true,
  options: {
    photo: { type: 'string', multiple: true, default: [] },
    kinds: { type: 'string', default: 'web,thumb,cover' },
    variants: { type: 'string', default: '2' },
    text: { type: 'string' },
    title: { type: 'string' },
    'title-b': { type: 'string' },
    'title-c': { type: 'string' },
    guest: { type: 'string', multiple: true, default: [] },
    note: { type: 'string' },
    refs: { type: 'string', default: '4' },
    model: { type: 'string', default: 'google/gemini-nano-banana-3' },
    resolution: { type: 'string' },
    api: { type: 'string', default: 'https://ogrodje.si/graphql' },
    out: { type: 'string', default: join(import.meta.dirname, 'out') },
    'dry-run': { type: 'boolean', default: false },
    help: { type: 'boolean', short: 'h', default: false },
  },
})

if (args.help || (!positionals[0] && !args.title)) {
  console.log(HELP)
  process.exit(args.help ? 0 : 1)
}

type Kind = 'web' | 'thumb' | 'cover'
type Size = { width: number; url: string }
type Image = { url: string; sizes: Size[] }
type Episode = {
  code: string | null
  title: string
  titleB?: string | null
  titleC?: string | null
  show?: string | null
  people: { name: string; roles: string[]; avatar: Image | null }[]
}
type Released = { code: string; thumbnail: Image | null; web: Image | null; cover: Image | null }
/** An image the model is shown: a URL or a data: URL, and what it is, which the prompt says */
type Reference = { url: string; what: string }

const kinds = args.kinds.split(',').map((kind) => kind.trim()) as Kind[]
for (const kind of kinds) if (!['web', 'thumb', 'cover'].includes(kind)) fail(`Unknown kind ${kind}: web, thumb or cover`)
const variants = Number(args.variants)
const key = process.env.OPENROUTER_API_KEY
if (!args['dry-run'] && !key) fail('OPENROUTER_API_KEY is not set (devenv loads it; or export it)')

// --- MetaOS: the episode, and the latest released episodes' artwork as the style ---

async function graphql<T>(query: string, variables: object = {}): Promise<T> {
  const token = process.env.METAOS_TOKEN
  const response = await fetch(args.api, {
    method: 'POST',
    headers: { 'content-type': 'application/json', ...(token ? { authorization: `Bearer ${token}` } : {}) },
    body: JSON.stringify({ query, variables }),
  })
  const body = (await response.json()) as { data?: T; errors?: { message: string }[] }
  if (!response.ok || !body.data) fail(`MetaOS answered ${response.status}: ${JSON.stringify(body.errors ?? body)}`)
  return body.data
}

const IMAGE = 'url sizes { width url }'
const ref = positionals[0]
let episode: Episode | null = null
if (ref) {
  episode = (
    await graphql<{ episode: Episode | null }>(
      `query($ref: String!) { episode(ref: $ref) { code title titleB titleC show people { name roles avatar { ${IMAGE} } } } }`,
      { ref },
    )
  ).episode
  if (!episode && !args.title)
    fail(`MetaOS has no episode ${ref} it shows you: set METAOS_TOKEN for one that isn't released, or give --title and --guest`)
}

const title = args.title ?? episode!.title
const guests = args.guest.length
  ? args.guest.map((name) => ({ name, avatar: null as Image | null }))
  : (episode?.people ?? []).filter((person) => person.roles.includes('GUEST'))
const code = episode?.code ?? ref ?? slug(title)

const released = (
  await graphql<{ releasedEpisodes: Released[] }>(
    `query($limit: Int!) { releasedEpisodes(limit: $limit) { code thumbnail { ${IMAGE} } web { ${IMAGE} } cover { ${IMAGE} } } }`,
    { limit: Number(args.refs) + 1 },
  )
).releasedEpisodes.filter((done) => done.code !== episode?.code).slice(0, Number(args.refs))

/** An image's copy about this wide, never its original, which may be 16 MB */
const copy = (image: Image, width = 1280) =>
  image.sizes.find((size) => size.width === width)?.url ?? image.sizes.at(-1)?.url ?? image.url

function dataUrl(file: string): string {
  if (!existsSync(file)) fail(`No such photo: ${file}`)
  const type = { '.png': 'png', '.jpg': 'jpeg', '.jpeg': 'jpeg', '.webp': 'webp' }[extname(file).toLowerCase()]
  if (!type) fail(`${file}: a photo is PNG, JPEG or WebP`)
  return `data:image/${type};base64,${readFileSync(file).toString('base64')}`
}

const photos: Reference[] = args.photo.length
  ? args.photo.map((file) => ({ url: dataUrl(file), what: `a photo of the guest${guests.length > 1 ? 's' : ''}` }))
  : guests.flatMap((guest) => (guest.avatar ? [{ url: copy(guest.avatar, 640), what: `a photo of ${guest.name}` }] : []))
if (!photos.length) console.warn('! No photos of the guests: the model will make people up. Give it --photo.')
else if (!args.photo.length) console.warn('! Using the guests\' avatars from MetaOS; a frame of the recording (--photo) looks far better.')

const style = (kind: Kind): Reference[] =>
  released.flatMap((done) => {
    const image = kind === 'cover' ? done.cover : kind === 'web' ? done.web : done.thumbnail
    return image ? [{ url: copy(image), what: `episode ${done.code}'s ${kind === 'thumb' ? 'thumbnail' : kind === 'web' ? 'web picture' : 'cover'}, for its style` }] : []
  })

// --- The prompts ---

const HOUSE = `Ogrodje is a Slovenian podcast about software, engineering and technology. Its episode artwork has one
house style, which the reference artwork shows: a near-black background; behind the people, one big flat graphic in
Ogrodje's brand, e.g. its tall, blocky, pixel-like OGRODJE wordmark in acid yellow, or huge pink curly brackets with
pink blocks; the people as real photographs, cut out and placed in front of it, graded pink and magenta; heavy, visible film
grain and noise and a little chromatic aberration over everything, as in a print. Flat, bold, editorial, like a poster, not 3D, not
glossy, no gradients, no stock-photo look.`

const LIKENESS = `Keep every person exactly as they are in their photos: their face, hair, glasses, build and clothes.
Never invent, beautify or change a face, and add no one who isn't in the photos.`

function listed(references: Reference[]): string {
  return references.map((reference, i) => `Image ${i + 1}: ${reference.what}.`).join('\n')
}

function webPrompt(references: Reference[]): string {
  return `${HOUSE}

${listed(references)}

Make a new 16:9 picture for the episode "${title}"${guests.length ? `, with ${names()}` : ''}, in exactly this style,
as one more in the series. ${LIKENESS} Put the people to the right of the middle, large, cropped at the chest or
waist, with a podcast microphone where it fits. No text: no letters, titles or names, but the OGRODJE wordmark when
it's the graphic. Leave the left half calm, as the title goes there on the thumbnail.${note()}`
}

function thumbPrompt(text: string, references: Reference[], fromBase: boolean): string {
  return `${HOUSE}

${listed(references)}

${fromBase ? `Add the title to image 1, changing nothing else in it.` : `Make a new 16:9 thumbnail for the episode, in exactly this style, as one more in the series. ${LIKENESS}`}
The title is, exactly, letter for letter: «${text}»
Set it as the reference thumbnails do: huge, as big as theirs, its lines filling most of the image's height on the
left half, left-aligned, on up to five lines, readable on a phone, in a bold geometric sans-serif, in their pink, with their slight cyan and green colour fringe. Where it starts with a name and a colon,
that part may be pink and the rest white, as in one of them. Spell the Slovenian letters (č, š, ž, ć, đ) exactly as
given; add no other text.${note()}`
}

function coverPrompt(references: Reference[], fromBase: boolean): string {
  return `${HOUSE}

${listed(references)}

${fromBase ? 'Make a square 1:1 cover from image 1, as the reference covers are made from their episodes\' pictures: the same people and graphic, recomposed for a square, the people large.' : `Make a new square 1:1 cover for the episode, in exactly the style of the reference covers. ${LIKENESS}`}
${guests.length ? `Write ${names()}'s name small, in white, in the lower right, on two lines, as the reference covers do, letter for letter: «${guests.map((guest) => guest.name).join(', ')}». No other text` : 'No text'} but the OGRODJE wordmark when it's the graphic.${note()}`
}

function names(): string {
  return guests.map((guest) => guest.name).join(' and ')
}

function note(): string {
  return args.note ? `\n\n${args.note}` : ''
}

// --- OpenRouter ---

type Generated = { bytes: Buffer; type: string; cost: number }

async function generate(prompt: string, references: Reference[], aspect: '16:9' | '1:1'): Promise<Generated> {
  const resolution = args.resolution ?? (aspect === '1:1' ? '4K' : '2K')
  const response = await fetch('https://openrouter.ai/api/v1/images', {
    method: 'POST',
    headers: { authorization: `Bearer ${key}`, 'content-type': 'application/json', 'X-Title': 'MetaOS artwork experiments' },
    body: JSON.stringify({
      model: args.model,
      prompt,
      aspect_ratio: aspect,
      resolution,
      input_references: references.map((reference) => ({ type: 'image_url', image_url: { url: reference.url } })),
    }),
  })
  const body = (await response.json().catch(() => null)) as {
    data?: { b64_json?: string; url?: string; media_type?: string }[]
    usage?: { cost?: number }
    error?: { message?: string }
  } | null
  if (!response.ok || !body?.data?.[0]) throw new Error(`OpenRouter answered ${response.status}: ${body?.error?.message ?? JSON.stringify(body)}`)
  const image = body.data[0]
  const bytes = image.b64_json
    ? Buffer.from(image.b64_json, 'base64')
    : Buffer.from(await (await fetch(image.url!)).arrayBuffer())
  return { bytes, type: image.media_type ?? 'image/png', cost: body.usage?.cost ?? 0 }
}

// --- Saving: the model's own, and a copy of exactly MetaOS's size, named as Upload artwork places it ---

const run = join(args.out, code, new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19))
let spent = 0

/** Scaled to cover width × height, then cropped in the middle, with macOS's sips; elsewhere, the model's size alone */
function fitted(file: string, width: number, height: number, name: string): string | null {
  if (process.platform !== 'darwin') return null
  const size = (key: string) => Number(/: (\d+)/.exec(execFileSync('sips', ['-g', key, file]).toString())![1])
  const scale = Math.max(width / size('pixelWidth'), height / size('pixelHeight'))
  const out = join(run, name)
  execFileSync('sips', ['-s', 'format', 'png', '-z', String(Math.ceil(size('pixelHeight') * scale)), String(Math.ceil(size('pixelWidth') * scale)), file, '--out', out], { stdio: 'ignore' })
  execFileSync('sips', ['--cropToHeightWidth', String(height), String(width), out], { stdio: 'ignore' })
  return out
}

async function make(
  what: string,
  name: string,
  prompt: string,
  references: Reference[],
  aspect: '16:9' | '1:1',
): Promise<string> {
  const log = { what, model: args.model, prompt, references: references.map((reference) => (reference.url.startsWith('data:') ? `${reference.what} (a local file)` : reference.url)) }
  if (args['dry-run']) {
    console.log(`\n=== ${what} (${aspect}) ===\n${prompt}\n\nReferences:\n${log.references.map((r) => `  ${r}`).join('\n')}`)
    return ''
  }
  const started = Date.now()
  const image = await generate(prompt, references, aspect)
  spent += image.cost
  const raw = join(run, `raw-${name}.${image.type.split('/')[1]?.replace('jpeg', 'jpg') ?? 'png'}`)
  writeFileSync(raw, image.bytes)
  writeFileSync(join(run, `raw-${name}.json`), JSON.stringify(log, null, 2))
  const [width, height] = aspect === '1:1' ? [3000, 3000] : [1920, 1080]
  const exact = fitted(raw, width, height, `${name}.png`)
  console.log(`  ${what}: ${basename(exact ?? raw)} ($${image.cost.toFixed(3)}, ${Math.round((Date.now() - started) / 1000)} s)`)
  return raw
}

const thumbs = [
  { text: args.text ?? title, suffix: 'thumb1' },
  ...(args.text ? [] : [
    ...((args['title-b'] ?? episode?.titleB) ? [{ text: (args['title-b'] ?? episode?.titleB)!, suffix: 'thumb2' }] : []),
    ...((args['title-c'] ?? episode?.titleC) ? [{ text: (args['title-c'] ?? episode?.titleC)!, suffix: 'thumb3' }] : []),
  ]),
]

async function variant(v: number): Promise<void> {
  const name = (suffix: string) => `${code}-${suffix}${variants > 1 ? `-v${v}` : ''}`
  const own = (file: string): Reference => ({ url: dataUrl(file), what: 'the picture to work from' })
  const done = async (label: string, job: () => Promise<string>) => {
    try {
      return await job()
    } catch (error) {
      console.error(`  ${label}: ${(error as Error).message}`)
      return ''
    }
  }

  let web = ''
  if (kinds.includes('web')) {
    const references = [...photos, ...style('web')]
    web = await done(`v${v} web`, () => make(`v${v} web`, name('web'), webPrompt(references), references, '16:9'))
  }
  const base: Reference[] = web
    ? [own(web)]
    : args['dry-run'] && kinds.includes('web') ? [{ url: '(the web picture above)', what: 'the picture to work from' }] : []
  const fromBase = base.length > 0
  const jobs: Promise<string>[] = []
  if (kinds.includes('thumb'))
    for (const thumb of thumbs) {
      const references = [...base, ...(fromBase ? [] : photos), ...style('thumb')]
      jobs.push(done(`v${v} ${thumb.suffix}`, () => make(`v${v} ${thumb.suffix}`, name(thumb.suffix), thumbPrompt(thumb.text, references, fromBase), references, '16:9')))
    }
  if (kinds.includes('cover')) {
    const references = [...base, ...photos, ...style('cover')]
    jobs.push(done(`v${v} cover`, () => make(`v${v} cover`, name('cover'), coverPrompt(references, fromBase), references, '1:1')))
  }
  await Promise.all(jobs)
}

function slug(text: string): string {
  return text.normalize('NFD').replace(/[̀-ͯ]/g, '').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '').slice(0, 40)
}

function fail(message: string): never {
  console.error(message)
  process.exit(1)
}

console.log(`${code}: «${title}»${guests.length ? ` with ${names()}` : ''}; ${photos.length} photo(s), ${released.length} episodes' artwork as the style; ${args.model}`)
if (!args['dry-run']) {
  mkdirSync(run, { recursive: true })
  console.log(`Saving to ${run}`)
}
await Promise.all(Array.from({ length: variants }, (_, i) => variant(i + 1)))
if (!args['dry-run']) {
  console.log(`Spent $${spent.toFixed(2)}.${process.platform === 'darwin' ? ' The *.png files are MetaOS\'s sizes, named as Upload artwork places them; raw-* are as the model made them.' : ' Resize them to 1920 × 1080 and 3000 × 3000 before uploading.'}`)
}
