<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { cancelClipSuggestions } from '@/clipRequests'
import { type ClipSuggestionRun, isRunOn, runText, runsShown } from '@/clips'
import { errorMessage } from '@/graphql'
import { formatWhen } from '@/transcriptions'
import { useLocale } from '@/useLocale'

// The runs that find moments, as a line each: those on (waiting for an agent, getting the video and transcript first,
// the agent reading), with Cancel, and the latest if it found nothing, failed or was cancelled, with why. Those that
// found moments are their suggestions, which the list shows. [compact], in an episode's clips, leaves the episode out.
const props = defineProps<{ runs: ClipSuggestionRun[], compact?: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const { t, dateLocale, path } = useLocale()

const shown = computed(() => runsShown(props.runs))
const cancelling = ref<string>()
const error = ref<string>()

async function cancel(run: ClipSuggestionRun) {
  if (cancelling.value) return
  cancelling.value = run.id
  error.value = undefined
  try {
    await cancelClipSuggestions(run.id)
    emit('changed')
  } catch (e) {
    error.value = errorMessage(e, t)
  } finally {
    cancelling.value = undefined
  }
}
</script>

<template>
  <section v-if="shown.length" class="runs" :aria-label="t('clips.runs.heading')">
    <ul>
      <li v-for="run in shown" :key="run.id" class="run" :class="run.status.toLowerCase()">
        <span class="status" :role="isRunOn(run) ? 'status' : undefined">{{ runText(run, t, dateLocale) }}</span>
        <span class="what">
          <template v-if="!compact && run.episode">
            <RouterLink :to="path(`/episodes/${run.episode.code ?? run.episode.id}`)" lang="sl">
              {{ run.episode.code ?? run.episode.title }}</RouterLink>
            <template v-if="run.mediaName"> · </template>
          </template>
          <span v-if="run.mediaName" class="file">{{ run.mediaName }}</span>
          <span v-if="run.notes" class="notes" lang="sl"> · {{ t('clips.runs.notes', { notes: run.notes }) }}</span>
        </span>
        <span class="when">{{ formatWhen(run.createdAt, dateLocale) }}<template v-if="run.requestedBy"> · {{ run.requestedBy }}</template></span>
        <button v-if="isRunOn(run)" type="button" class="button small" :aria-disabled="cancelling === run.id || undefined" @click="cancel(run)">
          {{ cancelling === run.id ? t('clips.row.cancelling') : t('common.cancel') }}
        </button>
        <span v-if="run.error && run.status === 'FAILED'" class="why">{{ run.error }}</span>
      </li>
    </ul>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped lang="scss">
ul {
  margin: 0;
  padding: 0;
  list-style: none;
}

// A line each, under a rule, as the list's rows are
.run {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 16px;
  padding: 11px 0;
  border-top: 1px solid var(--rule);
  font-size: var(--text-small);
  line-height: 20px;
}

.status {
  font-weight: 600;

  .queued &,
  .preparing &,
  .running & {
    color: var(--accent-text);
  }
}

.what {
  flex: 1 1 240px;
  min-width: 0;
  color: var(--muted);
  overflow-wrap: anywhere;

  a {
    color: var(--ink);

    &:hover {
      text-decoration: underline;
    }
  }
}

.when {
  color: var(--muted);
  white-space: nowrap;
}

.why {
  flex-basis: 100%;
  color: var(--accent-text);
}

.error {
  margin: 8px 0 0;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--accent-text);
}

.button[aria-disabled='true'] {
  cursor: progress;
}
</style>
