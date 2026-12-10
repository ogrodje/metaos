<script setup lang="ts">
import { onMounted, ref, useId } from 'vue'
import { errorMessage, graphql } from '@/graphql'
import type { Person } from '@/people'
import { useLocale } from '@/useLocale'

// A person's profile, as they keep it themselves once they're a member, or the team does (OG-109, Profiles.kt): their
// bio and where they're online, through updateProfile. Their name and email are the team's, so they aren't here; their
// picture is PictureEdit's. Empty clears a field.
type Profile = Pick<Person, 'id' | 'bio' | 'homepageUrl' | 'linkedinUrl' | 'twitterUrl' | 'instagramUrl' | 'facebookUrl' | 'githubUrl'>

const props = defineProps<{ person: Profile }>()

const emit = defineEmits<{
  saved: []
  close: []
}>()

const { t } = useLocale()
const id = useId()

/** As Profiles.kt's MAX_BIO_LENGTH */
const MAX_BIO_LENGTH = 1000

const LINKS = [
  { field: 'homepageUrl', placeholder: 'https://' },
  { field: 'linkedinUrl', placeholder: 'https://www.linkedin.com/in/…' },
  { field: 'twitterUrl', placeholder: 'https://x.com/…' },
  { field: 'instagramUrl', placeholder: 'https://www.instagram.com/…' },
  { field: 'facebookUrl', placeholder: 'https://www.facebook.com/…' },
  { field: 'githubUrl', placeholder: 'https://github.com/…' },
] as const

type Field = 'bio' | (typeof LINKS)[number]['field']

const draft = ref<Record<Field, string>>({
  bio: props.person.bio ?? '',
  homepageUrl: props.person.homepageUrl ?? '',
  linkedinUrl: props.person.linkedinUrl ?? '',
  twitterUrl: props.person.twitterUrl ?? '',
  instagramUrl: props.person.instagramUrl ?? '',
  facebookUrl: props.person.facebookUrl ?? '',
  githubUrl: props.person.githubUrl ?? '',
})
const busy = ref(false)
const error = ref<unknown>()
const bio = ref<HTMLTextAreaElement>()

onMounted(() => bio.value?.focus())

const UPDATE_PROFILE = `mutation ($personId: ID!, $bio: String, $homepageUrl: String, $linkedinUrl: String, $twitterUrl: String,
  $instagramUrl: String, $facebookUrl: String, $githubUrl: String) {
  updateProfile(personId: $personId, bio: $bio, homepageUrl: $homepageUrl, linkedinUrl: $linkedinUrl,
    twitterUrl: $twitterUrl, instagramUrl: $instagramUrl, facebookUrl: $facebookUrl, githubUrl: $githubUrl) { id }
}`

async function save() {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try {
    const values = Object.fromEntries(Object.entries(draft.value).map(([field, value]) => [field, value.trim()]))
    await graphql(UPDATE_PROFILE, { personId: props.person.id, ...values })
    emit('saved')
    emit('close')
  } catch (e) {
    error.value = e
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <form class="profile" :aria-label="t('profile.edit')" @submit.prevent="save" @keydown.esc.prevent="emit('close')">
    <div class="field">
      <label :for="`${id}-bio`" class="label">{{ t('profile.bio') }}</label>
      <textarea :id="`${id}-bio`" ref="bio" v-model="draft.bio" class="input" rows="3" :maxlength="MAX_BIO_LENGTH" :readonly="busy"
                :placeholder="t('profile.bioPlaceholder')" :aria-describedby="`${id}-bio-hint`"/>
      <p :id="`${id}-bio-hint`" class="hint">{{ t('profile.bioHint') }}</p>
    </div>
    <div class="links">
      <div v-for="link in LINKS" :key="link.field" class="field">
        <label :for="`${id}-${link.field}`" class="label">{{ t(`profile.links.${link.field}`) }}</label>
        <input :id="`${id}-${link.field}`" v-model="draft[link.field]" class="input" type="url" inputmode="url" autocomplete="url"
               :readonly="busy" :placeholder="link.placeholder">
      </div>
    </div>
    <p class="hint">{{ t('profile.teamKeeps') }}</p>
    <div class="row">
      <button type="submit" class="button primary" :aria-disabled="busy || undefined">{{ busy ? t('profile.saving') : t('common.save') }}</button>
      <button type="button" class="button" :disabled="busy" @click="emit('close')">{{ t('common.cancel') }}</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ errorMessage(error, t) }}</p>
  </form>
</template>

<style scoped lang="scss">
.profile {
  display: flex;
  flex-direction: column;
  gap: 16px;
  max-width: 680px;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}

.links {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 16px;

  @media (max-width: 640px) {
    grid-template-columns: minmax(0, 1fr);
  }
}

.label {
  font-size: var(--text-small);
  line-height: 20px;
  font-weight: 500;
  color: var(--secondary);
}

textarea.input {
  height: auto;
  padding: 8px 12px;
  resize: vertical;
}

.input {
  padding: 0 12px;
}

.row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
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
