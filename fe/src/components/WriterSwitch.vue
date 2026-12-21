<script setup lang="ts">
import { ref } from 'vue'
import { errorMessage, graphql } from '@/graphql'
import { useLocale } from '@/useLocale'

// Whether a person writes posts (Posts.kt), which the team turns on and off on their page: on, they publish at once,
// with no one approving first; off, they write no more, and what they published stays. Their address, once they have one.
const props = defineProps<{
  person: { id: string, name: string, handle: string | null, writer: boolean }
}>()

const emit = defineEmits<{ changed: [] }>()

const { t } = useLocale()

const busy = ref(false)
const error = ref<string>()

async function toggle() {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try {
    await graphql(`mutation ($id: ID!, $writer: Boolean!) { setPersonWriter(personId: $id, writer: $writer) { id writer handle } }`,
      { id: props.person.id, writer: !props.person.writer })
    emit('changed')
  } catch (e) {
    error.value = errorMessage(e, t)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="writer-switch">
    <p class="state">
      <span class="dot" :class="{ on: person.writer }" aria-hidden="true"/>
      {{ person.writer ? t('posts.writerOn', { name: person.name }) : t('posts.writerOff', { name: person.name }) }}
    </p>
    <p v-if="person.handle" class="handle">ogrodje.si/people/{{ person.handle }}</p>
    <button type="button" class="button small" :aria-disabled="busy || undefined" @click="toggle">
      {{ person.writer ? t('posts.turnOff') : t('posts.turnOn') }}
    </button>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </div>
</template>

<style scoped lang="scss">
.writer-switch {
  display: grid;
  justify-items: start;
  gap: 8px;
  font-size: var(--text-small);
  line-height: 20px;
}

.state {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--secondary);
}

// Writing on is the accent; off, a hairline
.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--hairline-strong);

  &.on {
    background: var(--accent);
  }
}

.handle {
  font-family: var(--font-mono);
  font-size: var(--text-caption);
  color: var(--muted);
}

.error {
  color: var(--accent-text);
}
</style>
