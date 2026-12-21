<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { useLiveRefresh } from '@/changes'
import LoadError from '@/components/LoadError.vue'
import LoadingRows from '@/components/LoadingRows.vue'
import PageHeader from '@/components/PageHeader.vue'
import SignInPrompt from '@/components/SignInPrompt.vue'
import { errorMessage, graphql } from '@/graphql'
import { editorPath, POST_ITEM_FIELDS, type PostItem, postDay, statusText, writerPath } from '@/posts'
import { useAuthStore } from '@/stores/auth'
import { useLocale } from '@/useLocale'

// Where a writer writes (OG-143, Posts.kt): a new post by its title, then their posts, what they're writing first, the
// published, then the archived; and their address, /people/<handle>, which they change here. In the browser only.

// What they're writing is in its draft, its title too, until it's published
type MyPost = PostItem & { draft: { title: string, savedAt: string } | null }

interface WritePage {
  me: { writer: boolean, person: { id: string, name: string, handle: string | null } | null } | null
  myPosts: MyPost[]
}

const auth = useAuthStore()
const router = useRouter()
const { t, dateLocale, path } = useLocale()

const page = ref<WritePage>()
const error = ref<string>()

async function load(quietly = false) {
  try {
    const me = await graphql<Pick<WritePage, 'me'>>('{ me { writer person { id name handle } } }')
    const myPosts = me.me?.person ? (await graphql<Pick<WritePage, 'myPosts'>>(`{ myPosts { ${POST_ITEM_FIELDS} draft { title savedAt } } }`)).myPosts : []
    page.value = { ...me, myPosts }
    error.value = undefined
  } catch (e) {
    if (quietly) throw e
    error.value = errorMessage(e, t)
  }
}

watch(() => [auth.ready, auth.member], () => {
  if (auth.ready && auth.member) void load()
}, { immediate: true })
useLiveRefresh(() => (auth.member ? load(true) : undefined))

const writer = computed(() => page.value?.me?.writer === true && !!page.value.me.person)
const handle = computed(() => page.value?.me?.person?.handle ?? null)

// What they're writing (never published, taken off, or with changes not yet out), what's out, and what's archived
const writing = computed(() => (page.value?.myPosts ?? []).filter((post) => post.status !== 'PUBLISHED' || post.draft))
const published = computed(() => (page.value?.myPosts ?? []).filter((post) => post.status === 'PUBLISHED' && !post.draft && !post.archived))
const archived = computed(() => (page.value?.myPosts ?? []).filter((post) => post.status === 'PUBLISHED' && !post.draft && post.archived))
const groups = computed(() => [
  { key: 'writing', title: t('write.writing'), posts: writing.value },
  { key: 'published', title: t('write.published'), posts: published.value },
  { key: 'archived', title: t('write.archived'), posts: archived.value },
].filter((group) => group.posts.length))

// A new post: its title, then the editor
const title = ref('')
const starting = ref(false)
const startError = ref<string>()

async function start() {
  if (!title.value.trim() || starting.value) return
  starting.value = true
  startError.value = undefined
  try {
    const { createPost } = await graphql<{ createPost: { id: string } }>(
      'mutation ($title: String!) { createPost(title: $title) { id } }', { title: title.value.trim() },
    )
    await router.push(path(editorPath(createPost)))
  } catch (e) {
    startError.value = errorMessage(e, t)
  } finally {
    starting.value = false
  }
}

// Their address
const editingHandle = ref(false)
const newHandle = ref('')
const handleError = ref<string>()

async function saveHandle() {
  handleError.value = undefined
  try {
    await graphql('mutation ($handle: String!) { setMyHandle(handle: $handle) { id handle } }', { handle: newHandle.value.trim() })
    editingHandle.value = false
    await load(true)
  } catch (e) {
    handleError.value = errorMessage(e, t)
  }
}

function changeHandle() {
  newHandle.value = handle.value ?? ''
  editingHandle.value = true
}

function savedOn(post: MyPost) {
  return postDay(post.draft?.savedAt ?? post.updatedAt, dateLocale.value)
}
</script>

<template>
  <main class="content">
    <LoadingRows v-if="!auth.ready" :rows="4" :label="t('write.loading')"/>
    <SignInPrompt v-else-if="!auth.member" :title="t('write.signIn.title')">{{ t('write.signIn.text') }}</SignInPrompt>
    <LoadError v-else-if="error" :what="t('write.what')" :error="error" @retry="load()"/>
    <LoadingRows v-else-if="!page" :rows="4" :label="t('write.loading')"/>
    <section v-else-if="!writer" class="not-writer">
      <h1>{{ t('pages.write') }}</h1>
      <p v-if="!page.me?.person">{{ t('write.noPerson') }}</p>
      <p v-else>{{ t('write.notWriter') }}</p>
    </section>

    <template v-else>
      <PageHeader :title="t('pages.write')" :count="page.myPosts.length">
        <template v-if="handle && !editingHandle">
          {{ t('write.address') }}
          <RouterLink class="address" :to="path(writerPath(handle))">ogrodje.si/people/{{ handle }}</RouterLink>
          <button type="button" class="text-button" @click="changeHandle">{{ t('write.changeAddress') }}</button>
        </template>
      </PageHeader>

      <form v-if="editingHandle" class="handle-form" @submit.prevent="saveHandle">
        <label for="handle">{{ t('write.newAddress') }}</label>
        <span class="field"><span class="prefix">ogrodje.si/people/</span><input id="handle" v-model="newHandle" class="input" autocomplete="off" spellcheck="false"></span>
        <button type="submit" class="button small primary">{{ t('common.save') }}</button>
        <button type="button" class="button small" @click="editingHandle = false">{{ t('common.cancel') }}</button>
        <p class="hint">{{ t('write.addressHint') }}</p>
        <p v-if="handleError" class="error" role="alert">{{ handleError }}</p>
      </form>

      <form class="new" @submit.prevent="start">
        <label for="new-title" class="visually-hidden">{{ t('write.newTitle') }}</label>
        <input id="new-title" v-model="title" class="input" :placeholder="t('write.newTitle')" maxlength="120" autocomplete="off">
        <button type="submit" class="button primary" :aria-disabled="!title.trim() || starting || undefined">{{ t('write.start') }}</button>
        <p v-if="startError" class="error" role="alert">{{ startError }}</p>
      </form>

      <p v-if="!page.myPosts.length" class="note">{{ t('write.none') }}</p>

      <section v-for="group in groups" :key="group.key" :aria-labelledby="`write-${group.key}`">
        <div class="heading">
          <h2 :id="`write-${group.key}`">{{ group.title }}</h2>
          <span class="count">{{ group.posts.length }}</span>
        </div>
        <ul class="my-posts">
          <li v-for="post in group.posts" :key="post.id" class="row">
            <RouterLink class="title" :to="path(editorPath(post))" :lang="post.language">
              {{ post.draft?.title || post.title || t('write.untitled') }}
            </RouterLink>
            <span class="status" :class="{ hidden: post.hidden }">{{ statusText(post, t) }}</span>
            <span class="saved">{{ t('write.savedOn', { date: savedOn(post) }) }}</span>
            <RouterLink v-if="post.path && post.status === 'PUBLISHED'" class="open" :to="path(post.path)">{{ t('write.open') }}</RouterLink>
            <span v-else/>
          </li>
        </ul>
      </section>
    </template>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';

.not-writer {
  display: grid;
  gap: 12px;
  max-width: 560px;

  h1 {
    font-size: var(--text-page);
    line-height: 34px;
    font-weight: 600;
  }

  p {
    color: var(--secondary);
  }
}

.address {
  margin: 0 8px 0 4px;
  font-family: var(--font-mono);
  font-size: var(--text-small);
  @include page.link;
}

.handle-form {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  margin-top: -32px;

  label {
    width: 100%;
    font-size: var(--text-small);
    font-weight: 500;
  }

  .field {
    display: inline-flex;
    align-items: center;
    gap: 2px;
  }

  .prefix {
    font-family: var(--font-mono);
    font-size: var(--text-small);
    color: var(--muted);
  }

  .hint {
    width: 100%;
    font-size: var(--text-caption);
    color: var(--muted);
  }
}

// A title, and Start writing
.new {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;

  .input {
    flex: 1 1 320px;
    font-size: var(--text-lead);
  }

  .error {
    width: 100%;
  }
}

.my-posts {
  padding: 0;
  list-style: none;
}

.row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 200px 220px 80px;
  align-items: baseline;
  column-gap: 16px;
  padding: 12px 0;
  border-top: 1px solid var(--rule);

  .title {
    font-weight: 500;
    text-wrap: pretty;

    &:hover {
      color: var(--accent-text);
    }
  }

  .status, .saved, .open {
    font-size: var(--text-small);
    color: var(--muted);
  }

  .status.hidden {
    color: var(--accent-text);
  }

  .open {
    justify-self: end;
    @include page.link;
  }
}

.note {
  color: var(--secondary);
}

.error {
  font-size: var(--text-small);
  color: var(--accent-text);
}

@media (max-width: 640px) {
  .row {
    grid-template-columns: minmax(0, 1fr) auto;

    .title {
      grid-column: 1 / -1;
    }
  }
}
</style>
