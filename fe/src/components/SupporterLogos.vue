<script setup lang="ts">
import { computed, ref } from 'vue'
import { keepUnchanged, useLiveRefresh } from '@/changes'
import { graphql } from '@/graphql'
import { src, srcset } from '@/images'
import { byTier, isWordmark, siteName, SUPPORTER_FIELDS, type Supporter, tierName } from '@/organisations'
import { useFirstLoad } from '@/ssr'
import { useLocale } from '@/useLocale'

// Ogrodje's supporters and partners, by tier, as ogrodje.si listed them: on the home page under a heading, the tiers in
// two columns with a rule between them, and in the footer of the other pages in a line. Logos only, in greyscale until
// hovered or focused, so they don't compete with the episodes; their names are their alt texts and tooltips, and one
// without a logo is its name. Each leads to the organisation's website. Rendered on the server, as the page they're on
// is, once for both (the same key).
const props = defineProps<{ large?: boolean }>()

const { t } = useLocale()

const supporters = ref<Supporter[]>()

async function fetchSupporters() {
  return (await graphql<{ supporters: Supporter[] }>(`{ supporters { ${SUPPORTER_FIELDS} } }`)).supporters
}

// Nothing rather than an error: they're the page's edge, not what it's for
const first = await useFirstLoad('supporters', fetchSupporters)
supporters.value = first.data

useLiveRefresh(async () => {
  supporters.value = keepUnchanged(supporters.value, await fetchSupporters())
})

const tiers = computed(() => byTier(supporters.value ?? []))

// The logo's height, which its width follows: a word mark is lower, as one as tall as a square logo would look too big
function height(logo: NonNullable<Supporter['logo']>) {
  const tall = props.large ? 44 : 22
  return isWordmark(logo) ? Math.round(tall * 0.6) : tall
}
</script>

<template>
  <section v-if="tiers.length" class="supporters" :class="{ large }"
           :aria-labelledby="large ? 'supporters-heading' : undefined"
           :aria-label="large ? undefined : t('organisations.supportersLabel')">
    <div v-if="large" class="heading">
      <h2 id="supporters-heading">{{ t('organisations.supporters') }}</h2>
    </div>
    <div class="tiers">
      <div v-for="group in tiers" :key="group.tier" class="tier">
        <component :is="large ? 'h3' : 'p'" class="tier-name">{{ tierName(group.tier, t) }}</component>
        <ul>
          <li v-for="organisation in group.organisations" :key="organisation.id">
            <component :is="organisation.websiteUrl ? 'a' : 'span'" class="supporter" :href="organisation.websiteUrl ?? undefined"
                       :title="organisation.websiteUrl ? t('organisations.visit', { name: organisation.name, site: siteName(organisation.websiteUrl) }) : organisation.name"
                       :target="organisation.websiteUrl ? '_blank' : undefined" :rel="organisation.websiteUrl ? 'noopener' : undefined">
              <img v-if="organisation.logo" :src="src(organisation.logo, large ? 320 : 160)" :srcset="srcset(organisation.logo)"
                   :sizes="`${Math.ceil(height(organisation.logo) * organisation.logo.width / organisation.logo.height)}px`"
                   :height="height(organisation.logo)"
                   :width="Math.round(height(organisation.logo) * organisation.logo.width / organisation.logo.height)"
                   :class="{ wordmark: isWordmark(organisation.logo) }" :alt="organisation.name">
              <span v-else class="name">{{ organisation.name }}</span>
            </component>
          </li>
        </ul>
      </div>
    </div>
  </section>
</template>

<style scoped lang="scss">
@use '../assets/heading';

// The footer's: a line, each tier's label then its logos, a rule between the tiers; a tier a line on phones
.tiers {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 20px;
}

.tier {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 16px;

  & + & {
    padding-left: 20px;
    border-left: 1px solid var(--hairline);
  }

  @media (max-width: 640px) {
    flex-basis: 100%;

    & + & {
      padding-left: 0;
      border-left: 0;
    }
  }
}

.tier-name {
  font-size: var(--text-micro);
  line-height: 16px;
  font-weight: 600;
  letter-spacing: .06em;
  text-transform: uppercase;
  color: var(--muted);
}

ul {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 18px;
  padding: 0;
  list-style: none;
}

.supporter {
  display: grid;
  place-items: center;
  height: 24px;

  // In greyscale and faded until hovered or focused, then in its colours
  img {
    display: block;
    width: auto;
    height: 22px;
    max-width: 90px;
    object-fit: contain;
    filter: grayscale(1);
    opacity: .6;
    transition: filter .2s, opacity .2s;

    &.wordmark {
      height: 14px;
    }
  }

  // An organisation without a logo, by its name: grey too, readable as text
  .name {
    font-size: var(--text-caption);
    line-height: 16px;
    font-weight: 600;
    color: var(--muted);
    white-space: nowrap;
    transition: color .2s;
  }
}

a.supporter:hover, a.supporter:focus-visible {
  img {
    filter: none;
    opacity: 1;
  }

  .name {
    color: var(--ink);
  }
}

@media (prefers-reduced-motion: reduce) {
  .supporter img, .supporter .name {
    transition: none;
  }
}

// The home page's: a heading, then the tiers in two columns with a rule between them; one under the other on phones
.large {
  .tiers {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(0, 1fr));
    gap: 0;
    padding-top: 8px;
  }

  .tier {
    flex-direction: column;
    align-items: stretch;
    gap: 16px;
    padding: 4px 32px;

    &:first-child {
      padding-left: 0;
    }
  }

  .tier + .tier {
    border-left: 1px solid var(--hairline);
  }

  .tier-name {
    font-size: var(--text-caption);
  }

  ul {
    gap: 16px 32px;
  }

  .supporter {
    height: 44px;

    img {
      height: 44px;
      max-width: 130px;

      &.wordmark {
        height: 26px;
      }
    }

    .name {
      font-size: var(--text-small);
      line-height: 18px;
      white-space: normal;
      max-width: 130px;
    }
  }

  @media (max-width: 640px) {
    .tiers {
      grid-template-columns: 1fr;
    }

    .tier {
      padding: 16px 0;
    }

    .tier + .tier {
      border-left: 0;
      border-top: 1px solid var(--hairline);
    }

    ul {
      gap: 14px 26px;
    }

    .supporter {
      height: 36px;

      img {
        height: 36px;
        max-width: 100px;

        &.wordmark {
          height: 22px;
        }
      }
    }
  }
}
</style>
