import MarkdownIt from 'markdown-it'

// Raw HTML stays text (html: false) and links go only to safe protocols (markdown-it's own check), so no summary or
// comment can run a script here, AI-written ones included. Single line breaks stay breaks, as the summaries are written;
// in a post (Posts.kt) they don't, as Markdown is written for posts, a paragraph by a blank line.
const markdown = new MarkdownIt({ html: false, linkify: true, breaks: true })
const article = new MarkdownIt({ html: false, linkify: true, breaks: false, typographer: false })
// Bare domains (ogrodje.si) are links too, as before markdown-it 15 turned that off
markdown.linkify.set({ fuzzyLink: true })
article.linkify.set({ fuzzyLink: true })

// Where pictures may load from. A picture loads as soon as the page shows it, so its host learns who looked, and its URL
// carries whatever the writer put in it, e.g. text an agent was steered into copying there. A picture from anywhere
// else is shown as a link, which waits for a click.
//
// - media.ogrodje.si: MetaOS's own public bucket, nothing there that isn't public already.
// - Dropbox and Koofr shared links: anyone can make one, an outsider too, so a link's owner may see that it was opened
//   (Dropbox counts views of shared links) and Dropbox and Koofr see who opened it. What they don't give the owner is
//   the request itself, so a URL can't carry text out the way one to the writer's own server can. Drop these two if
//   that's still too much.
//
// MetaOS's own /dropbox/thumbnail and /koofr/thumbnail aren't here: they need the sign-in token, which an <img> can't
// send (graphql.ts fetchObjectUrl).
const IMAGE_HOSTS = new Set([
  'media.ogrodje.si',
  // Dropbox: dl.dropboxusercontent.com for files, www.dropbox.com for shared links with ?raw=1
  'dl.dropboxusercontent.com',
  'www.dropbox.com',
  // Koofr's shared links
  'app.koofr.net',
])

// Development's public bucket, which Google serves at its own host: there, only that bucket, not anyone's
const IMAGE_PREFIXES = ['https://storage.googleapis.com/ogrodje-metaos-public-dev/']

/** Whether a picture at [src] may load by itself: https, and one of [IMAGE_HOSTS] exactly, or under [IMAGE_PREFIXES] */
export function imageAllowed(src: string): boolean {
  try {
    const url = new URL(src)
    if (url.protocol !== 'https:' || url.username || url.password) return false
    return IMAGE_HOSTS.has(url.hostname) || IMAGE_PREFIXES.some((prefix) => url.href.startsWith(prefix) && !url.pathname.includes('..'))
  } catch {
    // Relative, or not a URL at all
    return false
  }
}

// Links lead out of MetaOS, so they open in a tab of their own
const openInTab = 'target="_blank" rel="noopener noreferrer"'

function safely(renderer: typeof markdown, { lazy }: { lazy: boolean }) {
  const linkOpen = renderer.renderer.rules.link_open ?? ((tokens, index, options, _env, self) => self.renderToken(tokens, index, options))
  renderer.renderer.rules.link_open = (tokens, index, options, env, self) => {
    tokens[index]?.attrSet('target', '_blank')
    tokens[index]?.attrSet('rel', 'noopener noreferrer')
    return linkOpen(tokens, index, options, env, self)
  }

  // A picture from elsewhere: a link to it, named by its alt text. In a post, pictures load as they're scrolled to.
  const image = renderer.renderer.rules.image!
  renderer.renderer.rules.image = (tokens, index, options, env, self) => {
    const token = tokens[index]!
    const src = String(token.attrGet('src') ?? '')
    if (imageAllowed(src)) {
      if (lazy) token.attrSet('loading', 'lazy')
      return image(tokens, index, options, env, self)
    }
    const text = self.renderInlineAsText(token.children ?? [], options, env) || src
    return `<a href="${renderer.utils.escapeHtml(src)}" ${openInTab}>${renderer.utils.escapeHtml(text)}</a>`
  }
}

safely(markdown, { lazy: false })
safely(article, { lazy: true })

export const renderMarkdown = (source: string) => markdown.render(source)

/** A post's text (Posts.kt): paragraphs by blank lines, as Markdown is written for posts */
export const renderArticle = (source: string) => article.render(source)
