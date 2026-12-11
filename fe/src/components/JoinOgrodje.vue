<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { faDiscord, faGoogle } from '@fortawesome/free-brands-svg-icons'
import { faArrowRight, faIdBadge, faLightbulb, faMicrophone } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import { graphql } from '@/graphql'
import { DISCORD_INVITE } from '@/links'
import { personPath } from '@/people'
import { useAuthStore } from '@/stores/auth'
import { useLocale } from '@/useLocale'

// The home page's call to join Ogrodje's professionals (OG-109), as its vision says it: by professionals, for
// professionals and with them. For a visitor, what a member does and the sign-ins; for a member, the same three, as
// links: the ideas to vote on, what's in the works, and their profile, once the person they are is known.
const props = defineProps<{ member?: boolean }>()

const auth = useAuthStore()
const { t, path } = useLocale()

// The person a member is, by their account or their verified email; read in the browser only, once they're known
const me = ref<{ id: string } | null>(null)

async function loadMe() {
  if (!props.member) return
  try {
    me.value = (await graphql<{ me: { person: { id: string } | null } | null }>('{ me { person { id } } }')).me?.person ?? null
  } catch {
    me.value = null
  }
}

onMounted(loadMe)
watch(() => props.member, loadMe)
</script>

<template>
  <section class="join" aria-labelledby="join-ogrodje">
    <div class="pitch">
      <h2 id="join-ogrodje">{{ member ? t('join.memberTitle') : t('join.title') }}</h2>
      <p class="lead">{{ member ? t('join.memberLead') : t('join.lead') }}</p>
      <div v-if="!member" class="actions">
        <button type="button" class="button primary" @click="auth.login('discord')">
          <FontAwesomeIcon :icon="faDiscord"/>{{ t('auth.signInWith', { provider: 'Discord' }) }}
        </button>
        <button type="button" class="button" @click="auth.login('google')">
          <FontAwesomeIcon :icon="faGoogle"/>{{ t('auth.signInWith', { provider: 'Google' }) }}
        </button>
      </div>
      <RouterLink class="vision" :to="path('/vizija')">{{ t('join.vision') }}<FontAwesomeIcon :icon="faArrowRight"/></RouterLink>
    </div>

    <ul class="points">
      <li>
        <FontAwesomeIcon class="icon" :icon="faMicrophone"/>
        <div>
          <RouterLink v-if="member" class="name" :to="path('/episodes')">{{ t('join.follow') }}</RouterLink>
          <strong v-else class="name">{{ t('join.follow') }}</strong>
          <p>{{ t('join.followText') }}</p>
        </div>
      </li>
      <li>
        <FontAwesomeIcon class="icon" :icon="faLightbulb"/>
        <div>
          <RouterLink v-if="member" class="name" :to="path('/ideas')">{{ t('join.vote') }}</RouterLink>
          <strong v-else class="name">{{ t('join.vote') }}</strong>
          <p>{{ t('join.voteText') }}</p>
        </div>
      </li>
      <li>
        <FontAwesomeIcon class="icon" :icon="faIdBadge"/>
        <div>
          <RouterLink v-if="member && me" class="name" :to="path(personPath(me))">{{ t('join.profile') }}</RouterLink>
          <strong v-else class="name">{{ t('join.profile') }}</strong>
          <p>{{ member && !me ? t('join.profileUnknown') : t('join.profileText') }}</p>
        </div>
      </li>
    </ul>

    <div class="community">
      <FontAwesomeIcon class="icon" :icon="faDiscord"/>
      <div class="text">
        <strong class="name">{{ t('join.discord') }}</strong>
        <p>{{ t('join.discordText') }}</p>
      </div>
      <a class="button" :href="DISCORD_INVITE" target="_blank" rel="noopener">
        <FontAwesomeIcon :icon="faDiscord"/>{{ t('join.discordJoin') }}
      </a>
    </div>
  </section>
</template>

<style scoped lang="scss">
// The pitch at the left, what a member does at the right, under a rule as the page's other sections; one column on phones
.join {
  display: grid;
  grid-template-columns: minmax(0, 5fr) minmax(0, 6fr);
  gap: 24px 56px;
  padding: 32px;
  border: 1px solid var(--hairline);
  border-radius: var(--radius);
  background: var(--surface);

  @media (max-width: 800px) {
    grid-template-columns: minmax(0, 1fr);
    padding: 24px;
  }
}

.pitch {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 12px;

  h2 {
    font-size: var(--text-page);
    line-height: 1.2;
    font-weight: 650;
    letter-spacing: -0.02em;
  }

  .lead {
    max-width: 480px;
    font-size: var(--text-lead);
    line-height: 1.5;
    color: var(--secondary);
  }
}

.actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 4px;
}

.vision {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--accent-text);

  &:hover {
    text-decoration: underline;
  }
}

.community {
  grid-column: 1 / -1;
  display: grid;
  grid-template-columns: 20px minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
  padding-top: 24px;
  border-top: 1px solid var(--rule);

  .icon {
    align-self: start;
    margin-top: 3px;
    color: #5865F2;
  }

  .name {
    font-weight: 600;
    color: var(--ink);
  }

  p {
    margin-top: 2px;
    color: var(--secondary);
  }

  @media (max-width: 800px) {
    grid-template-columns: 20px minmax(0, 1fr);

    .button {
      grid-column: 1 / -1;
      justify-content: center;
    }
  }
}

.points {
  display: flex;
  flex-direction: column;
  padding: 0;
  list-style: none;

  li {
    display: grid;
    grid-template-columns: 20px minmax(0, 1fr);
    gap: 12px;
    padding: 14px 0;
    border-top: 1px solid var(--rule);

    &:first-child {
      padding-top: 0;
      border-top: 0;
    }
  }

  .icon {
    margin-top: 3px;
    color: var(--accent-text);
  }

  .name {
    font-weight: 600;
    color: var(--ink);
  }

  a.name:hover {
    color: var(--accent-text);
  }

  p {
    margin-top: 2px;
    color: var(--secondary);
  }
}
</style>
