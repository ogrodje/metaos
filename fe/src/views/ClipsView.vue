<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { I18nT } from 'vue-i18n'
import { useClips, useClipSuggestionRuns } from '@/clipRequests'
import {
  CLIP_STYLES, filterClips, inStatus, inStyle, split, splitSuggested, STATUS_FILTERS, type StatusFilter, STYLE_FILTERS,
  type StyleFilter, styleName,
} from '@/clips'
import ChipGroup from '@/components/ChipGroup.vue'
import ClipForm from '@/components/ClipForm.vue'
import ClipRow from '@/components/ClipRow.vue'
import ClipSuggestForm from '@/components/ClipSuggestForm.vue'
import ClipSuggestionRuns from '@/components/ClipSuggestionRuns.vue'
import FilterBar from '@/components/FilterBar.vue'
import LoadError from '@/components/LoadError.vue'
import LoadingRows from '@/components/LoadingRows.vue'
import NoMatch from '@/components/NoMatch.vue'
import PageHeader from '@/components/PageHeader.vue'
import SelectFilter from '@/components/SelectFilter.vue'
import SignInPrompt from '@/components/SignInPrompt.vue'
import { useFlag } from '@/flagState'
import { useClearQuery, useQueryState } from '@/query'
import { useAuthStore } from '@/stores/auth'
import { useLocale } from '@/useLocale'

// Clips of episodes' videos, the team's, while the flag clipper is on: what's being rendered, each with its place in
// line or how far it is, then the rest, the latest first, each to play, edit, render as finals, download or send to
// YouTube. Make a clip opens its form under the heading; Find moments asks an agent for moments to clip in an episode,
// whose run shows under it while it's on, and whose suggestions come first, each to accept or dismiss. Without the flag
// it says so, as it's being tried out.
const auth = useAuthStore()
const { t, path } = useLocale()
const clipper = useFlag('clipper')

// Staff's, and only while it's on; undefined while they load
const { clips, error, load } = useClips(() => (auth.team && clipper.value ? {} : null))

// The runs that find moments, the latest first
const { runs, load: loadRuns } = useClipSuggestionRuns(() => (auth.team && clipper.value ? {} : null))

// Whether the form to make a clip is open, or the one to find moments; each closes once it's done, which the list then
// shows, and opening one closes the other
const making = ref(false)
const suggesting = ref(false)

function made() {
  making.value = false
  void load(true).catch((e) => console.error('The clips did not load again', e))
}

function started() {
  suggesting.value = false
  void loadRuns()
}

function toggleMaking() {
  making.value = !making.value
  if (making.value) suggesting.value = false
}

function toggleSuggesting() {
  suggesting.value = !suggesting.value
  if (suggesting.value) making.value = false
}

// Which, as the address says, e.g. ?status=failed&style=bold
const status = useQueryState<StatusFilter>('status', 'all', STATUS_FILTERS)
const style = useQueryState<StyleFilter>('style', 'all', STYLE_FILTERS)
const find = useQueryState('q', '')
const clear = useClearQuery()

const all = computed(() => clips.value ?? [])
const filtering = computed(() => status.value !== 'all' || style.value !== 'all' || find.value.trim() !== '')

// Each with how many it has; one with none is left out, unless it's the one chosen
const statuses = computed(() => STATUS_FILTERS
  .map((value) => ({ value, title: t(`clips.filter.${value}`), count: all.value.filter((clip) => inStatus(clip, value)).length }))
  .filter((option) => option.value === 'all' || option.count || option.value === status.value))

const styles = computed(() => [
  { value: 'all' as const, title: t('clips.filter.anyStyle') },
  ...CLIP_STYLES.map((each) => {
    const value = each.toLowerCase() as StyleFilter
    return { value, title: styleName(each, t), count: all.value.filter((clip) => inStyle(clip, value)).length }
  }),
])

const shown = computed(() => filterClips(all.value, { status: status.value, style: style.value, find: find.value }))
// An agent's suggestions apart, then what's on and the rest
const sorted = computed(() => splitSuggested(shown.value))
const parts = computed(() => split(sorted.value.rest))
const reload = () => void load(true).catch((e) => console.error('The clips did not load again', e))
</script>

<template>
  <main class="content">
    <SignInPrompt v-if="auth.ready && !auth.authenticated" :title="t('clips.signIn.title')">
      <I18nT keypath="clips.signIn.text" scope="global">
        <template #usage><RouterLink class="usage" :to="path('/usage')">{{ t('pages.usage') }}</RouterLink></template>
      </I18nT>
    </SignInPrompt>

    <template v-else>
      <PageHeader :title="t('pages.clips')" :count="clips?.length" :shown="filtering && clips ? shown.length : undefined">
        {{ t('clips.about') }}
        <template v-if="auth.team && clipper" #actions>
          <button type="button" class="button" :aria-expanded="suggesting" aria-controls="suggest-clips" @click="toggleSuggesting">
            {{ suggesting ? t('common.cancel') : t('clips.suggest.find') }}
          </button>
          <button type="button" class="button" :class="{ primary: !making }" :aria-expanded="making" aria-controls="make-clip"
                  @click="toggleMaking">
            {{ making ? t('common.cancel') : t('clips.make') }}
          </button>
        </template>
      </PageHeader>

      <!-- Signed in as a member, not staff -->
      <p v-if="auth.ready && !auth.team" class="note">{{ t('clips.teamOnly') }}</p>

      <!-- Being tried out: the flag clipper, in Unleash -->
      <p v-else-if="auth.ready && !clipper" class="note">{{ t('clips.notOn') }}</p>

      <template v-else>
        <!-- Opened from the heading, as the page is a list like the others first -->
        <ClipForm v-if="making" id="make-clip" @created="made"/>
        <ClipSuggestForm v-if="suggesting" id="suggest-clips" @started="started"/>
        <ClipSuggestionRuns v-if="runs" :runs="runs" @changed="loadRuns"/>

        <FilterBar v-model:find="find" :placeholder="t('clips.filter.find')">
          <ChipGroup v-model="status" :label="t('clips.filter.status')" :options="statuses"/>
          <template #end>
            <SelectFilter v-model="style" :label="t('clips.filter.style')" :options="styles"/>
          </template>
        </FilterBar>

        <LoadError v-if="error" :what="t('clips.what')" :error="error" @retry="load()"/>
        <LoadingRows v-else-if="!clips" :rows="6" :label="t('clips.loading')"/>
        <p v-else-if="!clips.length" class="note">{{ t('clips.none') }}</p>
        <NoMatch v-else-if="!shown.length" :find="find" @clear="clear(['status', 'style', 'q'])">
          {{ t('clips.noMatch') }}
        </NoMatch>
        <div v-else class="parts">
          <section v-if="sorted.suggested.length" aria-labelledby="suggested-heading">
            <div class="heading">
              <h2 id="suggested-heading">{{ t('clips.suggested.heading') }}</h2><span class="count">{{ sorted.suggested.length }}</span>
            </div>
            <p class="note">{{ t('clips.suggested.note') }}</p>
            <ul class="list">
              <ClipRow v-for="clip in sorted.suggested" :key="clip.id" :clip="clip" @changed="reload"/>
            </ul>
          </section>
          <section v-if="parts.on.length" aria-labelledby="on-heading">
            <div class="heading"><h2 id="on-heading">{{ t('clips.onNow') }}</h2><span class="count">{{ parts.on.length }}</span></div>
            <ul class="list">
              <ClipRow v-for="clip in parts.on" :key="clip.id" :clip="clip" @changed="reload"/>
            </ul>
          </section>
          <section v-if="parts.rest.length" aria-labelledby="rest-heading">
            <div class="heading"><h2 id="rest-heading">{{ t('clips.earlier') }}</h2><span class="count">{{ parts.rest.length }}</span></div>
            <ul class="list">
              <ClipRow v-for="clip in parts.rest" :key="clip.id" :clip="clip" @changed="reload"/>
            </ul>
          </section>
        </div>
      </template>
    </template>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';

// What's on, then the rest, as far apart as the page's sections
.parts {
  display: flex;
  flex-direction: column;
  gap: 56px;
}

.list {
  margin: 0;
  padding: 0;
  list-style: none;
}

// API and MCP usage, which is in the footer, from the sign-in prompt's words
.usage {
  color: var(--accent-text);

  &:hover {
    text-decoration: underline;
  }
}
</style>
