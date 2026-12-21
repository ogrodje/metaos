<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, RouterLink, useRoute, useRouter } from 'vue-router'
import FactGroup from '@/components/FactGroup.vue'
import FactPanel from '@/components/FactPanel.vue'
import LoadError from '@/components/LoadError.vue'
import LoadingRows from '@/components/LoadingRows.vue'
import MarkdownText from '@/components/MarkdownText.vue'
import NotFound from '@/components/NotFound.vue'
import RemoveAsked from '@/components/RemoveAsked.vue'
import { errorMessage, graphql } from '@/graphql'
import { src, srcset } from '@/images'
import {
  changedFields, type DraftFields, draftFields, inserted, type Post, POST_EDIT_FIELDS, publishable, slugOf, statusText, writerPath,
} from '@/posts'
import { useAuthStore } from '@/stores/auth'
import { usePageTitle } from '@/title'
import { IMAGE_TYPES, uploadImage } from '@/uploads'
import { useLocale } from '@/useLocale'

// A post as its author writes it (OG-143, Posts.kt): its title, summary and text in Markdown, which it saves as they
// write, a moment after they stop, as a draft only they see; at the right, publishing it, its address, language and
// cover, and the rest. A save carries the draft's version, so one from another tab or an assistant isn't overwritten.

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const { t, dateLocale, path } = useLocale()

const id = String(route.params.id)

const post = ref<Post | null>()
const handle = ref<string | null>(null)
const error = ref<string>()

// What's in the editor, what was saved last, and the draft's version then
const fields = reactive<DraftFields>({ title: '', summary: '', body: '', language: 'sl' })
const saved = ref<DraftFields>({ ...fields })
const version = ref<number | null>(null)
const savedAt = ref<string | null>(null)

function take(loaded: Post) {
  post.value = loaded
  const now = draftFields(loaded)
  Object.assign(fields, now)
  saved.value = { ...now }
  version.value = loaded.draft?.version ?? null
  savedAt.value = loaded.draft?.savedAt ?? loaded.updatedAt
}

async function load() {
  try {
    const answer = await graphql<{ post: Post | null, me: { person: { handle: string | null } | null } | null }>(
      `query ($id: ID!) { post(id: $id) { ${POST_EDIT_FIELDS} } me { person { handle } } }`, { id },
    )
    handle.value = answer.me?.person?.handle ?? null
    if (!answer.post?.mine) {
      post.value = null
      return
    }
    take(answer.post)
    error.value = undefined
  } catch (e) {
    error.value = errorMessage(e, t)
  }
}

watch(() => [auth.ready, auth.member], () => {
  if (auth.ready && auth.member) void load()
}, { immediate: true })

usePageTitle(() => (fields.title ? fields.title : undefined))

const dirty = computed(() => Object.keys(changedFields(saved.value, { ...fields })).length > 0)

// Saving: a moment after they stop typing, at once with ⌘S, and before anything else is done with it
const saving = ref(false)
const saveError = ref<string>()
// Another save got there first, from another tab or an assistant: nothing's saved until it's loaded again
const conflict = ref(false)
let timer: ReturnType<typeof setTimeout> | undefined
let pending: Promise<void> | undefined

async function save(): Promise<void> {
  clearTimeout(timer)
  if (pending) await pending
  if (!dirty.value || conflict.value || !post.value) return
  const now = { ...fields }
  const changed = changedFields(saved.value, now)
  // A title and text are kept, as a post can't be without them; the rest clears when emptied
  if (changed.title !== undefined && !changed.title.trim()) delete changed.title
  if (!Object.keys(changed).length) return
  saving.value = true
  pending = (async () => {
    try {
      const { savePostDraft } = await graphql<{ savePostDraft: Post }>(
        `mutation ($id: ID!, $version: Int, $title: String, $summary: String, $body: String, $language: String) {
          savePostDraft(id: $id, version: $version, title: $title, summary: $summary, body: $body, language: $language) {
            ${POST_EDIT_FIELDS}
          }
        }`, { id, version: version.value, ...changed },
      )
      saved.value = { ...saved.value, ...changed }
      version.value = savePostDraft.draft?.version ?? version.value
      savedAt.value = savePostDraft.draft?.savedAt ?? savedAt.value
      post.value = { ...savePostDraft }
      saveError.value = undefined
    } catch (e) {
      const said = errorMessage(e, t)
      if (/saved elsewhere/i.test(String((e as Error)?.message ?? '')) || /saved elsewhere/i.test(said)) conflict.value = true
      saveError.value = said
    } finally {
      saving.value = false
      pending = undefined
    }
  })()
  await pending
}

watch(fields, () => {
  if (!post.value || conflict.value) return
  clearTimeout(timer)
  timer = setTimeout(() => void save(), 1500)
})

function onKeydown(event: KeyboardEvent) {
  if ((event.metaKey || event.ctrlKey) && event.key === 's') {
    event.preventDefault()
    void save()
  }
}

// Leaving with what isn't saved: saved first, else asked
function beforeUnload(event: BeforeUnloadEvent) {
  if (dirty.value || saving.value) {
    void save()
    event.preventDefault()
  }
}
onMounted(() => window.addEventListener('beforeunload', beforeUnload))
onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', beforeUnload)
  clearTimeout(timer)
})
onBeforeRouteLeave(async () => {
  await save()
  return !conflict.value || !dirty.value || window.confirm(t('editor.leaveUnsaved'))
})

const savedText = computed(() => {
  if (conflict.value) return t('editor.conflict')
  if (saving.value) return t('editor.saving')
  if (saveError.value) return saveError.value
  if (dirty.value) return t('editor.unsaved')
  if (!savedAt.value) return ''
  const time = new Intl.DateTimeFormat(dateLocale.value, { hour: '2-digit', minute: '2-digit', timeZone: 'Europe/Ljubljana' })
    .format(new Date(savedAt.value))
  return t('editor.savedAt', { time })
})

// Writing, or seeing it as it'll be read
const tab = ref<'write' | 'preview'>('write')
const textarea = ref<HTMLTextAreaElement>()

// A picture in the text, or as its cover: sent to MetaOS's bucket, published, and its Markdown put where the cursor was
const file = ref<HTMLInputElement>()
const asCover = ref(false)
const uploading = ref<string>()
const uploadError = ref<string>()

function pickPicture(cover: boolean) {
  asCover.value = cover
  file.value?.click()
}

async function picked(event: Event) {
  const input = event.target as HTMLInputElement
  const chosen = input.files?.[0]
  input.value = ''
  if (!chosen || !post.value) return
  uploadError.value = undefined
  if (!IMAGE_TYPES.includes(chosen.type)) {
    uploadError.value = t('pictures.unsupported', { name: chosen.name })
    return
  }
  const cover = asCover.value
  const at = textarea.value ? [textarea.value.selectionStart, textarea.value.selectionEnd] : [fields.body.length, fields.body.length]
  await save()
  try {
    uploading.value = t('editor.uploading', { name: chosen.name })
    const upload = await uploadImage(chosen, chosen.type, (progress) => {
      uploading.value = progress.state === 'uploading'
        ? t('editor.uploadingPercent', { name: chosen.name, percent: progress.percent ?? 0 })
        : t('editor.publishingPicture')
    }, new AbortController().signal)
    const alt = chosen.name.replace(/\.[a-z0-9]+$/i, '').replace(/[-_]+/g, ' ')
    const { addPostImage } = await graphql<{ addPostImage: { markdown: string, post: Post } }>(
      `mutation ($id: ID!, $upload: ID!, $name: String!, $alt: String, $cover: Boolean) {
        addPostImage(id: $id, upload: $upload, name: $name, alt: $alt, cover: $cover) { markdown post { ${POST_EDIT_FIELDS} } }
      }`, { id, upload, name: chosen.name, alt, cover },
    )
    if (cover) {
      post.value = addPostImage.post
      version.value = addPostImage.post.draft?.version ?? version.value
    } else {
      const { value, cursor } = inserted(fields.body, at[0] ?? 0, at[1] ?? 0, addPostImage.markdown)
      fields.body = value
      tab.value = 'write'
      await nextTick()
      textarea.value?.focus()
      textarea.value?.setSelectionRange(cursor, cursor)
    }
  } catch (e) {
    uploadError.value = errorMessage(e, t)
  } finally {
    uploading.value = undefined
  }
}

const cover = computed(() => post.value?.draft?.cover ?? post.value?.cover ?? null)

async function removeCover() {
  await save()
  const { savePostDraft } = await graphql<{ savePostDraft: Post }>(
    `mutation ($id: ID!, $version: Int) { savePostDraft(id: $id, version: $version, removeCover: true) { ${POST_EDIT_FIELDS} } }`,
    { id, version: version.value },
  )
  post.value = savePostDraft
  version.value = savePostDraft.draft?.version ?? version.value
}

// Its address: from its title the first time, unless they give one; given later, the old one still leads to it
const slug = ref('')
const address = computed(() => slug.value.trim() || post.value?.slug || slugOf(fields.title) || 'zapis')
const ready = computed(() => publishable(fields))

const acting = ref(false)
const actError = ref<string>()
const justPublished = ref(false)

async function act(mutation: 'publishPost' | 'unpublishPost' | 'discardPostDraft' | 'archivePost' | 'unarchivePost') {
  if (acting.value || !post.value) return
  acting.value = true
  actError.value = undefined
  try {
    await save()
    if (conflict.value) return
    const withSlug = mutation === 'publishPost' && slug.value.trim()
    const answer = await graphql<Record<string, Post>>(
      `mutation ($id: ID!${withSlug ? ', $slug: String' : ''}) { changed: ${mutation}(id: $id${withSlug ? ', slug: $slug' : ''}) { ${POST_EDIT_FIELDS} } }`,
      withSlug ? { id, slug: slug.value.trim() } : { id },
    )
    take(answer.changed!)
    slug.value = ''
    justPublished.value = mutation === 'publishPost'
  } catch (e) {
    actError.value = errorMessage(e, t)
  } finally {
    acting.value = false
  }
}

async function remove() {
  await graphql('mutation ($id: ID!) { deletePost(id: $id) }', { id })
  await router.replace(path('/write'))
}

const published = computed(() => post.value?.status === 'PUBLISHED')
// What publishing would do: put it out, put its changes out, or nothing new
const publishLabel = computed(() => {
  if (!post.value) return ''
  if (post.value.status === 'PUBLISHED') return t('editor.publishChanges')
  if (post.value.status === 'UNPUBLISHED') return t('editor.publishAgain')
  return t('editor.publish')
})
const hasChanges = computed(() => post.value?.status !== 'PUBLISHED' || !!post.value?.draft || dirty.value)
</script>

<template>
  <main class="content" @keydown="onKeydown">
    <LoadingRows v-if="!auth.ready || (post === undefined && !error)" :rows="6" :label="t('editor.loading')"/>
    <LoadError v-else-if="error" :what="t('post.what')" :error="error" @retry="load()"/>
    <NotFound v-else-if="post === null" :title="t('editor.notFound')">{{ t('editor.notFoundText') }}</NotFound>

    <div v-else-if="post" class="workspace">
      <div class="main editor">
        <p class="back"><RouterLink :to="path('/write')">← {{ t('pages.write') }}</RouterLink></p>
        <label class="visually-hidden" for="post-title">{{ t('editor.title') }}</label>
        <textarea id="post-title" v-model="fields.title" class="title-input" rows="1" maxlength="120" :placeholder="t('editor.title')"
                  :lang="fields.language"/>
        <label class="visually-hidden" for="post-summary">{{ t('editor.summary') }}</label>
        <textarea id="post-summary" v-model="fields.summary" class="summary-input" rows="2" maxlength="300"
                  :placeholder="t('editor.summaryPlaceholder')" :lang="fields.language"/>

        <div class="box">
          <div class="toolbar">
            <div class="tabs" role="tablist" :aria-label="t('editor.text')">
              <button type="button" role="tab" :aria-selected="tab === 'write'" @click="tab = 'write'">{{ t('comments.writeTab') }}</button>
              <button type="button" role="tab" :aria-selected="tab === 'preview'" @click="tab = 'preview'">{{ t('comments.previewTab') }}</button>
            </div>
            <button type="button" class="text-button" :aria-disabled="!!uploading || undefined" @click="pickPicture(false)">
              {{ t('editor.insertPicture') }}
            </button>
          </div>
          <textarea v-show="tab === 'write'" ref="textarea" v-model="fields.body" class="body-input" :aria-label="t('editor.text')"
                    :placeholder="t('editor.bodyPlaceholder')" :lang="fields.language" spellcheck="true"/>
          <div v-if="tab === 'preview'" class="preview" :lang="fields.language">
            <MarkdownText v-if="fields.body.trim()" :source="fields.body" article/>
            <p v-else class="nothing">{{ t('comments.nothingToPreview') }}</p>
          </div>
          <p class="hint">{{ t('editor.markdownHint') }}</p>
        </div>
        <p v-if="uploading" class="progress" role="status">{{ uploading }}</p>
        <p v-if="uploadError" class="error" role="alert">{{ uploadError }}</p>
        <input ref="file" type="file" class="visually-hidden" :accept="IMAGE_TYPES.join(',')" tabindex="-1" @change="picked">
      </div>

      <FactPanel :label="t('editor.panel')">
        <FactGroup>
          <p class="status">
            <span class="state">{{ statusText(post, t) }}</span>
            <span class="saved" :class="{ problem: conflict || !!saveError }" role="status">{{ savedText }}</span>
          </p>
          <p v-if="conflict" class="conflict">
            {{ t('editor.conflictText') }}
            <button type="button" class="text-button" @click="conflict = false; saveError = undefined; load()">{{ t('editor.reload') }}</button>
          </p>
          <div class="publish">
            <button type="button" class="button primary" :aria-disabled="!ready || !hasChanges || acting || conflict || undefined"
                    :title="ready ? undefined : t('editor.needsTitleAndText')" @click="ready && hasChanges && act('publishPost')">
              {{ publishLabel }}
            </button>
            <RouterLink v-if="published && post.path" class="text-button" :to="path(post.path)">{{ t('editor.open') }}</RouterLink>
          </div>
          <p v-if="justPublished && published" class="done" role="status">{{ t('editor.published') }}</p>
          <p v-if="!ready" class="hint">{{ t('editor.needsTitleAndText') }}</p>
          <p v-if="actError" class="error" role="alert">{{ actError }}</p>
        </FactGroup>

        <FactGroup :title="t('editor.address')">
          <p class="slug"><span>ogrodje.si/people/{{ handle ?? '…' }}/</span><b>{{ address }}</b></p>
          <label class="visually-hidden" for="post-slug">{{ t('editor.address') }}</label>
          <input id="post-slug" v-model="slug" class="input small" :placeholder="post.slug ?? slugOf(fields.title)" autocomplete="off"
                 spellcheck="false">
          <p class="hint">{{ post.slug ? t('editor.addressChange') : t('editor.addressFirst') }}</p>
          <p v-if="handle" class="hint"><RouterLink :to="path(writerPath(handle))">{{ t('editor.yourPage') }}</RouterLink></p>
        </FactGroup>

        <FactGroup :title="t('editor.cover')">
          <img v-if="cover" class="cover" :src="src(cover, 640)" :srcset="srcset(cover)" sizes="336px" alt="">
          <div class="actions">
            <button type="button" class="button small" :aria-disabled="!!uploading || undefined" @click="pickPicture(true)">
              {{ cover ? t('editor.changeCover') : t('editor.addCover') }}
            </button>
            <RemoveAsked v-if="cover" :ask="t('editor.removeCover')" :remove="removeCover"/>
          </div>
        </FactGroup>

        <FactGroup :title="t('editor.settings')">
          <label class="field">
            <span>{{ t('editor.language') }}</span>
            <select v-model="fields.language" class="input small">
              <option value="sl">Slovenščina</option>
              <option value="en">English</option>
            </select>
          </label>
        </FactGroup>

        <FactGroup>
          <div class="actions">
            <button v-if="published && post.draft" type="button" class="text-button" @click="act('discardPostDraft')">{{ t('editor.discard') }}</button>
            <button v-if="published && !post.archived" type="button" class="text-button" @click="act('archivePost')">{{ t('post.archive') }}</button>
            <button v-if="published && post.archived" type="button" class="text-button" @click="act('unarchivePost')">{{ t('post.unarchive') }}</button>
            <button v-if="published" type="button" class="text-button" @click="act('unpublishPost')">{{ t('editor.unpublish') }}</button>
            <RemoveAsked :ask="t('editor.deleteAsk')" :remove="remove"/>
          </div>
        </FactGroup>
      </FactPanel>
    </div>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';
@use '../assets/pictures';

.editor {
  gap: 12px;
  max-width: 760px;
}

.back {
  font-size: var(--text-small);
  color: var(--muted);

  a:hover {
    color: var(--ink);
  }
}

// The title and summary as they'll be read: no boxes, the words themselves
.title-input, .summary-input {
  width: 100%;
  padding: 0;
  color: var(--ink);
  background: none;
  border: 0;
  outline: none;
  resize: none;
  font-family: inherit;

  &::placeholder {
    color: var(--faint);
  }
}

.title-input {
  font-size: var(--text-page);
  line-height: 34px;
  font-weight: 600;
  letter-spacing: -0.02em;
  field-sizing: content;
}

.summary-input {
  font-size: var(--text-lead);
  line-height: 26px;
  color: var(--secondary);
  field-sizing: content;
}

.box {
  margin-top: 8px;
  border: 1px solid var(--hairline);
  border-radius: var(--radius);

  &:focus-within {
    border-color: var(--hairline-strong);
  }
}

.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 8px 6px 6px;
  border-bottom: 1px solid var(--hairline);
}

.tabs {
  display: flex;
  gap: 2px;

  button {
    padding: 4px 10px;
    font-size: var(--text-small);
    line-height: 20px;
    color: var(--muted);
    background: none;
    border: 0;
    border-radius: var(--radius-sm);
    cursor: pointer;

    &[aria-selected='true'] {
      color: var(--ink);
      font-weight: 500;
      background: var(--hover);
    }
  }
}

.body-input {
  display: block;
  width: 100%;
  min-height: 520px;
  padding: 16px;
  font-family: inherit;
  font-size: var(--text-lead);
  line-height: 28px;
  color: var(--ink);
  background: none;
  border: 0;
  outline: none;
  resize: vertical;
  field-sizing: content;
}

.preview {
  min-height: 520px;
  padding: 16px;
}

.nothing, .hint {
  font-size: var(--text-caption);
  line-height: 18px;
  color: var(--muted);
}

.box > .hint {
  padding: 8px 16px;
  border-top: 1px solid var(--hairline);
}

.status {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  font-size: var(--text-small);
  line-height: 20px;

  .state {
    font-weight: 600;
  }

  .saved {
    color: var(--muted);

    &.problem {
      color: var(--accent-text);
    }
  }
}

.conflict {
  margin-top: 8px;
  font-size: var(--text-small);
  color: var(--accent-text);
}

.publish {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 12px 0 4px;
}

.done {
  font-size: var(--text-small);
  color: var(--secondary);
}

.slug {
  margin-bottom: 8px;
  font-family: var(--font-mono);
  font-size: var(--text-caption);
  line-height: 18px;
  color: var(--muted);
  word-break: break-all;

  b {
    font-weight: 500;
    color: var(--ink);
  }
}

.input.small {
  width: 100%;
}

.slug + label + .input, .input + .hint {
  margin-top: 6px;
}

.field {
  display: grid;
  gap: 4px;
  margin-bottom: 10px;
  font-size: var(--text-small);
  color: var(--secondary);
}

.cover {
  display: block;
  width: 100%;
  height: auto;
  margin-bottom: 8px;
  @include pictures.picture;
}

.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 16px;
}

.progress {
  font-size: var(--text-small);
  color: var(--secondary);
}

.error {
  font-size: var(--text-small);
  color: var(--accent-text);
}
</style>
