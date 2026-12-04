import { type H3Event, createError, defineEventHandler, getHeader } from 'h3'
import { askUnleash } from '../../../unleash'

// More than the SDK's counts of a few flags ever are
const MAX_BODY = 64 * 1024

// Reads the body chunk by chunk and stops at the limit, so a big one, or one that never ends, isn't buffered whole
async function readLimited(event: H3Event): Promise<string> {
  if (Number(getHeader(event, 'content-length') ?? 0) > MAX_BODY) throw createError({ statusCode: 413 })
  const chunks: Buffer[] = []
  let size = 0
  for await (const chunk of event.node.req) {
    size += chunk.length
    if (size > MAX_BODY) throw createError({ statusCode: 413 })
    chunks.push(chunk)
  }
  return Buffer.concat(chunks).toString('utf8') || '{}'
}

// How often the browser asked for each flag, which Unleash's SDK sends, so its UI says which flags are in use
export default defineEventHandler(async (event) => {
  const body = await readLimited(event)
  return askUnleash(event, '/client/metrics', { method: 'POST', body })
})
