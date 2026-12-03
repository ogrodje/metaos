<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { CANCEL_SESSION, type Episode } from '@/episodes'
import { errorMessage, graphql } from '@/graphql'
import { NOT_RECORDED } from '@/lists'
import { useLocale } from '@/useLocale'

// Calling a recording session off, on its page, under its heading: why, as cancel_session does over MCP
// (cancelSession). It stays, marked cancelled, and its episodes that weren't recorded are cancelled with it, which the
// form says, as moving one to another session first is how it's recorded another day.
const props = defineProps<{
  session: { id: string, episodes: Pick<Episode, 'id' | 'code' | 'title' | 'status'>[] }
}>()

const emit = defineEmits<{
  cancelled: []
  close: []
}>()

const { t } = useLocale()

const reason = ref('')
const busy = ref(false)
const error = ref<unknown>()
const input = ref<HTMLInputElement>()

onMounted(() => input.value?.focus())

// What's cancelled with it, by code, else by title
const withIt = computed(() => props.session.episodes
  .filter((episode) => NOT_RECORDED.includes(episode.status))
  .map((episode) => episode.code ?? episode.title))

async function cancel() {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try {
    await graphql(CANCEL_SESSION, { id: props.session.id, reason: reason.value.trim() || null })
    emit('cancelled')
    emit('close')
  } catch (e) {
    error.value = e
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <form class="cancel" @submit.prevent="cancel" @keydown.esc.prevent="emit('close')">
    <label for="cancel-reason" class="label">{{ t('sessions.cancelForm.reason') }}</label>
    <div class="row">
      <input id="cancel-reason" ref="input" v-model="reason" class="input" type="text" lang="sl" autocomplete="off" :readonly="busy"
             :placeholder="t('sessions.cancelForm.placeholder')" aria-describedby="cancel-hint">
      <button type="submit" class="button danger" :aria-disabled="busy || undefined">
        {{ busy ? t('sessions.cancelForm.cancelling') : t('sessions.cancel') }}
      </button>
      <button type="button" class="button" :disabled="busy" @click="emit('close')">{{ t('sessions.cancelForm.keep') }}</button>
    </div>
    <p id="cancel-hint" class="hint">
      {{ withIt.length ? t('sessions.cancelForm.withEpisodes', { episodes: withIt.join(', ') }) : t('sessions.cancelForm.stays') }}
    </p>
    <p v-if="error" class="error" role="alert">{{ errorMessage(error, t) }}</p>
  </form>
</template>

<style scoped lang="scss">
.cancel {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-width: 680px;
  margin-top: 12px;
}

.label {
  font-size: var(--text-small);
  line-height: 20px;
  font-weight: 500;
  color: var(--secondary);
}

.row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.input {
  flex: 1 1 280px;
  padding: 0 12px;
}

.hint {
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--muted);
}

.error {
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--accent-text);
}
</style>
