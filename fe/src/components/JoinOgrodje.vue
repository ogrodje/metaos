<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { I18nT } from 'vue-i18n'
import { RouterLink } from 'vue-router'
import { faDiscord, faGoogle } from '@fortawesome/free-brands-svg-icons'
import {
  faArrowRight, faArrowUpRightFromSquare, faBriefcase, faCircleCheck, faComments, faIdBadge, faLaptopCode, faLightbulb,
  faMicrophone, faNewspaper, faRobot,
} from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import { graphql } from '@/graphql'
import { DISCORD_INVITE } from '@/links'
import { personPath } from '@/people'
import { useAuthStore } from '@/stores/auth'
import { useLocale } from '@/useLocale'

// The home page's call to join Ogrodje's professionals (OG-109), as its vision says it: by professionals, for
// professionals and with them. Two doors, as signing in to ogrodje.si and joining Ogrodje's Discord server are two
// things, neither of which does the other. Each is built the same, so they weigh the same: the place's own mark, its
// name and a sentence, four things to do there, and its way in at its foot: membership here (for a member its four as
// links, once the person they are is known, and that they're signed in), and the chat on Discord, its channels by
// their names there, which opens in Discord.
const props = defineProps<{ member?: boolean }>()

const auth = useAuthStore()
const { t, path } = useLocale()

// The person a member is, by their account or their verified email; read in the browser only, once they're known
const me = ref<{ id: string, handle: string | null } | null>(null)

async function loadMe() {
  if (!props.member) return
  try {
    me.value = (await graphql<{ me: { person: { id: string, handle: string | null } | null } | null }>('{ me { person { id handle } } }')).me?.person ?? null
  } catch {
    me.value = null
  }
}

onMounted(loadMe)
watch(() => props.member, loadMe)
</script>

<template>
  <section class="join" aria-labelledby="join-ogrodje">
    <div class="intro">
      <h2 id="join-ogrodje">{{ member ? t('join.memberTitle') : t('join.title') }}</h2>
      <p class="lead">{{ member ? t('join.memberLead') : t('join.lead') }}</p>
    </div>

    <div class="doors">
      <section class="door" aria-labelledby="join-site">
        <header>
          <img class="mark" src="/favicon.png" alt=""/>
          <h3 id="join-site">{{ t('join.site') }}</h3>
          <p>{{ member ? t('join.siteMemberText') : t('join.siteText') }}</p>
        </header>

        <ul class="points">
          <li>
            <FontAwesomeIcon class="icon" :icon="faMicrophone"/>
            <RouterLink v-if="member" :to="path('/episodes')">{{ t('join.follow') }}</RouterLink>
            <span v-else>{{ t('join.follow') }}</span>
          </li>
          <li>
            <FontAwesomeIcon class="icon" :icon="faLightbulb"/>
            <RouterLink v-if="member" :to="path('/ideas')">{{ t('join.vote') }}</RouterLink>
            <span v-else>{{ t('join.vote') }}</span>
          </li>
          <li>
            <FontAwesomeIcon class="icon" :icon="faIdBadge"/>
            <RouterLink v-if="member && me" :to="path(personPath(me))">{{ t('join.profile') }}</RouterLink>
            <span v-else>{{ member ? t('join.profileUnknown') : t('join.profile') }}</span>
          </li>
          <li>
            <FontAwesomeIcon class="icon" :icon="faRobot"/>
            <RouterLink v-if="member" :to="path('/usage')">{{ t('join.assistant') }}</RouterLink>
            <span v-else>{{ t('join.assistant') }}</span>
          </li>
        </ul>

        <div class="way-in">
          <p v-if="member" class="signed-in"><FontAwesomeIcon :icon="faCircleCheck"/>{{ t('join.signedIn') }}</p>
          <template v-else>
            <button type="button" class="button" @click="auth.login('discord')">
              <FontAwesomeIcon :icon="faDiscord"/>{{ t('auth.signInWith', { provider: 'Discord' }) }}
            </button>
            <button type="button" class="button" @click="auth.login('google')">
              <FontAwesomeIcon :icon="faGoogle"/>{{ t('auth.signInWith', { provider: 'Google' }) }}
            </button>
          </template>
        </div>
      </section>

      <section class="door" aria-labelledby="join-chat">
        <header>
          <FontAwesomeIcon class="mark discord" :icon="faDiscord"/>
          <h3 id="join-chat">{{ t('join.discord') }}</h3>
          <p>{{ t('join.discordText') }}</p>
        </header>

        <ul class="points">
          <li>
            <FontAwesomeIcon class="icon" :icon="faComments"/>
            <span>{{ t('join.chat') }}</span>
          </li>
          <li>
            <FontAwesomeIcon class="icon" :icon="faLaptopCode"/>
            <I18nT keypath="join.share" scope="global" tag="span">
              <template #build><span class="channel">#build-n-hack</span></template>
            </I18nT>
          </li>
          <li>
            <FontAwesomeIcon class="icon" :icon="faNewspaper"/>
            <I18nT keypath="join.news" scope="global" tag="span">
              <template #news><span class="channel">#news-n-tools</span></template>
              <template #ai><span class="channel">#ai</span></template>
            </I18nT>
          </li>
          <li>
            <FontAwesomeIcon class="icon" :icon="faBriefcase"/>
            <I18nT keypath="join.jobs" scope="global" tag="span">
              <template #jobs><span class="channel">#jobs</span></template>
            </I18nT>
          </li>
        </ul>

        <div class="way-in">
          <a class="button" :href="DISCORD_INVITE" target="_blank" rel="noopener">
            {{ t('join.discordOpen') }}<FontAwesomeIcon class="external" :icon="faArrowUpRightFromSquare"/>
          </a>
        </div>
      </section>
    </div>

    <RouterLink class="vision" :to="path('/vizija')">{{ t('join.vision') }}<FontAwesomeIcon :icon="faArrowRight"/></RouterLink>
  </section>
</template>

<style scoped lang="scss">
.join {
  display: flex;
  flex-direction: column;
  gap: 24px;
}

.intro {
  h2 {
    font-size: var(--text-page);
    line-height: 34px;
    font-weight: 600;
    letter-spacing: -0.02em;
  }

  .lead {
    margin-top: 8px;
    max-width: 560px;
    font-size: var(--text-lead);
    line-height: 24px;
    color: var(--secondary);
  }
}

// Two doors, the same in every part, of the same width and height, their ways in level at their feet; one under the
// other on phones
.doors {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;

  @media (max-width: 800px) {
    grid-template-columns: minmax(0, 1fr);
  }
}

.door {
  display: flex;
  flex-direction: column;
  gap: 20px;
  padding: 24px;
  border: 1px solid var(--hairline);
  border-radius: var(--radius);
  background: var(--surface);

  @media (max-width: 640px) {
    padding: 20px;
  }

  header {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
  }

  h3 {
    margin-top: 16px;
    font-size: var(--text-section);
    line-height: 26px;
    font-weight: 600;
    letter-spacing: -0.01em;
  }

  header p {
    margin-top: 4px;
    color: var(--secondary);
  }
}

// Where each leads, by its own mark, in a row of the same height: ogrodje.si's, as the header has it (its shadow and
// brackets take some of it, so it's the row's whole height), and Discord's, in its colour
.mark {
  display: block;
  height: 32px;
}

.mark.discord {
  width: auto;
  height: 28px;
  margin: 2px 0;
  color: #5865F2;
}

// What each place is for, a line each, the same in both
.points {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 0;
  list-style: none;

  li {
    display: grid;
    grid-template-columns: 20px minmax(0, 1fr);
    gap: 12px;
    color: var(--ink);
  }

  .icon {
    margin-top: 4px;
    color: var(--accent-text);
  }

  a {
    text-decoration: underline;
    text-decoration-color: var(--faint);
    text-underline-offset: 3px;

    &:hover {
      color: var(--accent-text);
      text-decoration-color: currentColor;
    }
  }

  // A Discord channel's name as Discord writes it, kept whole on one line
  .channel {
    padding: 0 5px;
    border: 1px solid var(--hairline);
    border-radius: var(--radius-xs);
    white-space: nowrap;
    font-weight: 600;
    background: #FFFFFF;
  }
}

// The way in, at each door's foot under a rule, level in both
.way-in {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-top: auto;
  padding-top: 20px;
  border-top: 1px solid var(--rule);

  // On phones the buttons take the door's width, one under the other, so they line up
  @media (max-width: 640px) {
    .button {
      width: 100%;
      justify-content: center;
    }
  }
}

.signed-in {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-height: 44px;
  font-weight: 600;
  color: var(--success);
}

.external {
  font-size: var(--text-caption);
  color: var(--muted);
}

.vision {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  align-self: flex-start;
  font-size: var(--text-small);
  line-height: 20px;
  color: var(--accent-text);

  &:hover {
    text-decoration: underline;
  }
}
</style>
