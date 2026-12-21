<script setup lang="ts">
import {computed, nextTick, ref, watch} from 'vue'
import {RouterLink, useRoute, useRouter} from 'vue-router'
import {faDiscord, faGithub, faYoutube} from '@fortawesome/free-brands-svg-icons'
import {
  faBuilding, faCalendarDays, faClosedCaptioning, faHouse, faLightbulb, faMicrophone, faScissors, faUserGroup,
} from '@fortawesome/free-solid-svg-icons'
import {FontAwesomeIcon} from '@fortawesome/vue-fontawesome'
import {NuxtPage} from '#components'
import {useHead, useRuntimeConfig, useSwitchLocalePath} from '#imports'
import {keepUnchanged, useLiveRefresh} from '@/changes'
import {DISCORD_INVITE} from '@/links'
import {useFlag} from '@/flagState'
import LanguageSwitch from '@/components/LanguageSwitch.vue'
import LeetToggle from '@/components/LeetToggle.vue'
import SearchPalette from '@/components/SearchPalette.vue'
import SupporterLogos from '@/components/SupporterLogos.vue'
import UserMenu from '@/components/UserMenu.vue'
import {graphql} from '@/graphql'
import {ORGANISATIONS_PATH} from '@/organisations'
import {useAuthStore} from '@/stores/auth'
import {announcePage, fullTitle, pageName} from '@/title'
import {useLocale} from '@/useLocale'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const {t, dateLocale, path} = useLocale()
const switchLocalePath = useSwitchLocalePath()

// A route's title, its message key (router/index.ts), in the page's language
const routeTitle = (key: string | undefined) => (key ? t(key) : undefined)

// Every page: its title, by its route until it names itself (usePageTitle), its one address, without the query, for
// search engines and link previews, and the same page in the other language (hreflang, OG-58); a page about one thing,
// e.g. an episode, adds what it is (seo.ts). The address says the language, also the canonical one's.
const {siteUrl} = useRuntimeConfig().public
const address = computed(() => siteUrl + route.path)
const alternate = (code: 'sl' | 'en') => siteUrl + switchLocalePath(code)
useHead({
  htmlAttrs: {lang: dateLocale},
  titleTemplate: fullTitle,
  title: () => routeTitle(route.meta.title),
  link: [
    {rel: 'canonical', href: address},
    {rel: 'alternate', hreflang: 'sl-SI', href: () => alternate('sl')},
    {rel: 'alternate', hreflang: 'en-GB', href: () => alternate('en')},
    {rel: 'alternate', hreflang: 'x-default', href: () => alternate('sl')},
  ],
  meta: [
    {property: 'og:title', content: () => routeTitle(route.meta.title) ?? 'Ogrodje MetaOS'},
    {property: 'og:url', content: address},
    {property: 'og:type', content: 'website'},
    {property: 'og:locale', content: () => dateLocale.value.replace('-', '_')},
  ],
})

// Who MetaOS takes the signed-in user for, and their person, through their account: undefined until MetaOS has said,
// null when it isn't linked to anyone; and whether they may link accounts to people, which only one user may
const name = ref<string>()
const person = ref<{ id: string, handle: string | null } | null>()
const canLinkAccounts = ref(false)
// Whether they write posts (Posts.kt): staff, and members the team turned writing on for
const writer = ref(false)

interface Me {
  username: string | null
  person: { id: string, name: string, handle: string | null } | null
  canLinkAccounts: boolean
  writer: boolean
}

// Only the latest load counts: an earlier one may answer after it
let loads = 0

// Again when the user signs in or out, and quietly when MetaOS's data changes, e.g. as someone links their account to
// their person, when what's shown stays if it doesn't come
async function loadMe(quietly = false) {
  const load = ++loads
  if (!quietly) {
    name.value = auth.username
    person.value = undefined
    canLinkAccounts.value = false
    writer.value = false
  }
  if (!auth.authenticated) return
  try {
    const {me} = await graphql<{ me: Me | null }>('{ me { username person { id name handle } canLinkAccounts writer } }')
    if (load !== loads) return
    name.value = me?.person?.name ?? me?.username ?? auth.username
    person.value = keepUnchanged(person.value, me?.person ? {id: me.person.id, handle: me.person.handle} : null)
    canLinkAccounts.value = me?.canLinkAccounts === true
    writer.value = me?.writer === true
  } catch (error) {
    if (load !== loads) return
    if (quietly) throw error
    console.error('MetaOS does not know the signed-in user', error)
  }
}

watch(() => auth.authenticated, () => void loadMe(), {immediate: true})
useLiveRefresh(() => (auth.authenticated ? loadMe(true) : undefined))

// The pages, as tabs in the order they're used; the team's only for signed-in users, and while one who was signed in
// last time is checked, so they don't drop out and come back; Ideas members' too, who vote on them (OG-109). A new section, e.g. Partners or Analytics, is another tab
// here. API and MCP usage, how to connect to MetaOS, is in the footer. Organisations' address is another word in English,
// so it goes by its route (organisations.ts). Clips are there while they're tried out (the flag clipper, flags.ts).
const clipper = useFlag('clipper')
const pages = computed(() => [
  {key: 'home', to: path('/'), title: t('nav.home'), icon: faHouse},
  {key: 'episodes', to: path('/episodes'), title: t('nav.episodes'), icon: faMicrophone},
  {key: 'ideas', to: path('/ideas'), title: t('nav.ideas'), icon: faLightbulb, member: true},
  {key: 'people', to: path('/people'), title: t('nav.people'), icon: faUserGroup},
  {key: 'organisations', to: path(ORGANISATIONS_PATH), title: t('nav.organisations'), icon: faBuilding, team: true},
  {key: 'events', to: path('/dogodki'), title: t('nav.events'), icon: faCalendarDays},
  {key: 'transcriptions', to: path('/transcriptions'), title: t('nav.transcriptions'), icon: faClosedCaptioning, team: true},
  ...(clipper.value ? [{key: 'clips', to: path('/clips'), title: t('nav.clips'), icon: faScissors, team: true}] : []),
  {key: 'youtube', to: path('/youtube'), title: t('nav.youtube'), icon: faYoutube, team: true},
].filter((page) => (page.team ? auth.likelyTeam : !page.member || auth.member || auth.likelyTeam)))

// The home page has the supporters large; the others in the footer
const home = computed(() => String(route.name ?? '').startsWith('home___'))

// Going to another page, as a screen reader hears it: focus moves to the page, which starts there for the keyboard too,
// and its name is said once it's known. Not on the first page, nor when only the query changes, e.g. while a search
// is typed, nor when the page has put it somewhere itself, e.g. the search page in its field.
const content = ref<HTMLElement>()

router.afterEach((to, from, failure) => {
  if (failure || from.matched.length === 0 || to.path === from.path) return
  announcePage(routeTitle(to.meta.title))
  nextTick(() => {
    if (!content.value?.contains(document.activeElement)) content.value?.focus({preventScroll: true})
  })
})

// A page's tab is underlined on its own pages too: Episodes on an episode's, People on a person's; by its address in the
// page's language, e.g. /en/episodes
function current(to: string) {
  const home = path('/')
  return to === home ? route.path === home : route.path === to || route.path.startsWith(`${to}/`)
}

// The sign-in check didn't get an answer: loading the page again asks again
function reload() {
  location.reload()
}
</script>

<template>
  <a class="skip" href="#page">{{ t('app.skip') }}</a>

  <!-- One row: the logo, the pages as tabs, and at the right search and you; on narrower screens the tabs under them -->
  <header>
    <div class="bar">
      <RouterLink class="logo" :to="path('/')" :aria-label="t('app.logo')"><img src="/favicon.png" alt=""/></RouterLink>

      <nav class="pages" :aria-label="t('nav.main')">
        <RouterLink v-for="page in pages" :key="page.key" :to="page.to" :class="{ current: current(page.to) }"
                    :aria-current="current(page.to) ? 'page' : undefined">
          <FontAwesomeIcon :icon="page.icon"/>{{ page.title }}
        </RouterLink>
      </nav>

      <div v-if="auth.ready" class="actions">
        <!-- Search is the team's, as most of what it finds is -->
        <SearchPalette v-if="auth.team"/>
        <UserMenu :name="name" :person="person" :can-link-accounts="canLinkAccounts" :writer="writer"/>
      </div>
    </div>
  </header>

  <!-- On the team last time, while Keycloak is slow to say so: that it's being asked, then that it didn't answer -->
  <div v-if="auth.checkingSlowly || auth.unconfirmed" class="notice" role="status">
    <p v-if="auth.checkingSlowly">{{ t('app.checking') }}</p>
    <p v-else>
      {{ t('app.unconfirmed') }}
      <button type="button" class="text-button" @click="reload">{{ t('common.tryAgain') }}</button>
    </p>
  </div>

  <!-- Takes the height the header and footer leave, so the footer stays at the bottom of short pages -->
  <div id="page" ref="content" class="page" tabindex="-1">
    <NuxtPage/>
  </div>

  <p class="visually-hidden" aria-live="polite" aria-atomic="true">{{ pageName }}</p>

  <footer>
    <div v-if="!home" class="wrapper footer-supporters">
      <SupporterLogos/>
    </div>
    <div class="wrapper">
      <span class="name">Ogrodje MetaOS</span>
      <!-- Vision, guest instructions, how to connect to MetaOS over MCP or GraphQL, the privacy policy, then where Ogrodje is elsewhere -->
      <div class="links">
        <RouterLink class="page-link" :to="path('/vizija')">{{ t('app.vision') }}</RouterLink>
        <RouterLink class="page-link" :to="path('/navodila')">{{ t('app.instructions') }}</RouterLink>
        <RouterLink class="page-link" :to="path('/usage')">{{ t('app.usage') }}</RouterLink>
        <RouterLink class="page-link" :to="path('/zasebnost')">{{ t('app.privacy') }}</RouterLink>
        <LanguageSwitch/>
        <nav class="elsewhere" :aria-label="t('app.elsewhere')">
          <a class="icon-link" href="https://github.com/ogrodje/metaos" :title="t('app.github')" :aria-label="t('app.github')">
            <FontAwesomeIcon :icon="faGithub"/>
          </a>
          <a class="icon-link" :href="DISCORD_INVITE" :title="t('app.discord')" :aria-label="t('app.discord')">
            <FontAwesomeIcon :icon="faDiscord"/>
          </a>
          <LeetToggle/>
        </nav>
      </div>
    </div>
  </footer>
</template>

<style scoped lang="scss">

// For the keyboard: past the header's links, straight to the page. Shown only while it's focused.
.skip {
  position: absolute;
  top: 8px;
  left: 8px;
  z-index: 30;
  padding: 10px 14px;
  border-radius: var(--radius-sm);
  background: var(--ink);
  color: #FFFFFF;
  font-size: var(--text-small);
  line-height: 20px;
  font-weight: 500;
  transform: translateY(-200%);

  &:focus-visible {
    transform: none;
    color: #FFFFFF;
  }
}

header {
  border-bottom: 1px solid var(--hairline);
}

// The page's column, in one row: the logo lines up with what's under it, the tabs follow it, search and you at the
// right. The tabs keep their place while the right side waits for the sign-in check.
.bar {
  max-width: var(--content-width);
  margin: 0 auto;
  padding: 0 24px;
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  grid-template-areas: 'logo pages actions';
  align-items: center;
  column-gap: 28px;
  min-height: 60px;
}

.logo {
  grid-area: logo;
  display: flex;
  align-items: center;

  img {
    display: block;
    height: 40px;
  }
}

.actions {
  grid-area: actions;
  display: flex;
  gap: 12px;
  align-items: center;
}

// Tabs as tall as the bar, the current one underlined at its edge. When they don't fit, they scroll sideways and fade
// out at the edge.
.pages {
  grid-area: pages;
  align-self: stretch;
  display: flex;
  overflow-x: auto;
  scrollbar-width: none;
  mask-image: linear-gradient(to right, #000 calc(100% - 24px), transparent);

  &::-webkit-scrollbar {
    display: none;
  }

  a {
    display: inline-flex;
    flex: none;
    align-items: center;
    gap: 8px;
    padding: 0 12px;
    font-size: var(--text-body);
    line-height: 20px;
    font-weight: 500;
    color: var(--secondary);
    white-space: nowrap;

    // Each after its icon, quieter than its name
    svg {
      font-size: 13px;
      color: var(--muted);
    }

    &:hover {
      color: var(--ink);
    }

    // Inside the tab, as the strip clips anything outside it
    &:focus-visible {
      outline-offset: -8px;
      border-radius: var(--radius);
    }

    &.current {
      color: var(--ink);
      box-shadow: inset 0 -2px 0 var(--accent);

      svg {
        color: var(--accent-text);
      }
    }
  }
}

// Narrower: the logo and the right side in a row, the tabs under them, their first label lined up with the logo
@media (max-width: 800px) {
  .bar {
    grid-template-columns: minmax(0, 1fr) auto;
    grid-template-areas: 'logo actions' 'pages pages';
    min-height: 0;
  }

  .logo,
  .actions {
    height: 56px;
  }

  .pages {
    margin: 0 -12px;

    a {
      padding: 12px;
    }
  }
}

// Phones: the page's narrower gutter, and the tabs closer together, without their icons
@media (max-width: 640px) {
  .bar {
    padding: 0 16px;
  }

  .actions {
    gap: 8px;
  }

  .pages {
    margin: 0 -8px;

    a {
      padding: 10px 8px;

      svg {
        display: none;
      }
    }
  }
}

:global(#__nuxt) {
  display: flex;
  flex-direction: column;
  min-height: 100vh;
}

// Under the header, in the page's column, as quiet as a note
.notice {
  border-bottom: 1px solid var(--hairline);
  background: var(--hover);

  p {
    max-width: var(--content-width);
    margin: 0 auto;
    padding: 12px 24px;
    font-size: var(--text-small);
    line-height: 20px;
    color: var(--secondary);
  }

  button {
    margin-left: 4px;
  }

  @media (max-width: 640px) {
    p {
      padding: 12px 16px;
    }
  }
}

.page {
  flex: 1;

  // Focused by going to another page, not by the user: no ring
  &:focus {
    outline: none;
  }
}

// The header's container, without its line
// The name, and at the right the links, under it on the narrowest phones rather than broken up
footer {
  .wrapper {
    max-width: var(--content-width);
    min-height: 64px;
    margin: 0 auto;
    padding: 0 24px;
    display: flex;
    flex-wrap: wrap;
    justify-content: space-between;
    align-items: center;
    align-content: center;
    gap: 0 24px;
  }

  // Ogrodje's supporters and partners, between rules, above the rest
  .footer-supporters {
    min-height: 0;
    padding-top: 16px;
    padding-bottom: 16px;
    border-top: 1px solid var(--rule);
    border-bottom: 1px solid var(--rule);
    justify-content: flex-start;

    // When there are none
    &:empty {
      display: none;
    }
  }

  .name {
    font-size: var(--text-small);
    line-height: 20px;
    color: var(--muted);
    white-space: nowrap;
  }

  .links {
    display: flex;
    flex-wrap: wrap;
    justify-content: flex-end;
    align-items: center;
    gap: 8px;
    margin-left: auto;
  }

  // Quiet as the name, in a hit area as tall as the icons' beside it: vision, API and MCP usage, and the privacy policy
  .page-link {
    display: inline-flex;
    align-items: center;
    min-height: var(--icon-link);
    padding: 0 8px;
    border-radius: var(--radius);
    font-size: var(--text-small);
    line-height: 20px;
    color: var(--secondary);
    white-space: nowrap;

    &:hover {
      background: var(--hover);
      color: var(--ink);
    }

    &[aria-current='page'] {
      color: var(--ink);
    }
  }

  .elsewhere {
    display: flex;
    gap: 4px;
    // The glyphs, not their hit areas, line up with the content's edge
    margin-right: var(--icon-link-inset);

    a, button {
      color: var(--secondary);
    }
  }

  @media (max-width: 640px) {
    .wrapper {
      padding: 8px 16px;
    }
  }
}

</style>
