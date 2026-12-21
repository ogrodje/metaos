<script setup lang="ts">
import { computed, ref } from 'vue'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import { faChevronRight } from '@fortawesome/free-solid-svg-icons'
import { RouterLink } from 'vue-router'
import PostRow from '@/components/PostRow.vue'
import { src, srcset } from '@/images'
import { feedPath, type PostItem, postDate, postDay } from '@/posts'
import { useLocale } from '@/useLocale'
import { scoreText } from '@/votes'

// A writer's posts on their page (OG-143), first in it: the latest large, with its cover, then the rest of the current
// ones as rows, then the archived, folded. On your own page, where you write, and what to do with none yet.
const props = defineProps<{
  posts: PostItem[]
  handle: string | null
  // Your own page, and you write
  writesHere: boolean
}>()

const { t, dateLocale, path } = useLocale()

const current = computed(() => props.posts.filter((post) => !post.archived))
const archived = computed(() => props.posts.filter((post) => post.archived))
const latest = computed(() => current.value[0])
const rest = computed(() => (latest.value ? current.value.slice(1) : current.value))
const openArchive = ref(false)
</script>

<template>
  <section class="person-posts" aria-labelledby="posts">
    <div class="heading">
      <h2 id="posts">{{ t('posts.title') }}</h2>
      <span class="count">{{ posts.length }}</span>
      <span class="links">
        <a v-if="handle && posts.length" class="text-button" :href="feedPath(handle)">{{ t('posts.feed') }}</a>
        <RouterLink v-if="writesHere && posts.length" class="button small" :to="path('/write')">{{ t('posts.write') }}</RouterLink>
      </span>
    </div>

    <!-- None yet, on your own page: where to start -->
    <div v-if="!posts.length && writesHere" class="first">
      <p class="lead">{{ t('posts.firstTitle') }}</p>
      <p>{{ t('posts.firstText') }}</p>
      <RouterLink class="button primary" :to="path('/write')">{{ t('posts.writeFirst') }}</RouterLink>
    </div>

    <!-- The latest, large: its cover, title, summary, when and its score -->
    <article v-if="latest" class="latest" :class="{ covered: !!latest.cover }" :lang="latest.language">
      <RouterLink v-if="latest.cover" class="cover" :to="path(latest.path ?? '')" tabindex="-1" aria-hidden="true">
        <img :src="src(latest.cover, 640)" :srcset="srcset(latest.cover)" sizes="(max-width: 640px) 100vw, 320px" alt="">
      </RouterLink>
      <div class="text">
        <p class="kicker" lang="">{{ t('posts.latest') }}</p>
        <h3><RouterLink :to="path(latest.path ?? '')">{{ latest.title }}</RouterLink></h3>
        <p v-if="latest.summary" class="summary">{{ latest.summary }}</p>
        <p class="meta" lang="">
          <time v-if="postDate(latest)" :datetime="postDate(latest)!">{{ postDay(postDate(latest), dateLocale) }}</time>
          <span v-if="latest.votes.score">{{ scoreText(latest.votes.score) }}</span>
        </p>
      </div>
    </article>

    <template v-if="rest.length">
      <h3 v-if="latest" class="subheading">{{ t('posts.more') }} <span class="count">{{ rest.length }}</span></h3>
      <ul class="posts">
        <PostRow v-for="post in rest" :key="post.id" :post="post"/>
      </ul>
    </template>

    <!-- What they archived, folded: still at their addresses, no longer current -->
    <template v-if="archived.length">
      <h3 class="subheading archive">
        <button type="button" class="text-button" :aria-expanded="openArchive" @click="openArchive = !openArchive">
          <FontAwesomeIcon class="chevron" :class="{ open: openArchive }" :icon="faChevronRight"/>
          {{ t('posts.archive') }}
        </button>
        <span class="count">{{ archived.length }}</span>
      </h3>
      <ul v-if="openArchive" class="posts archived">
        <PostRow v-for="post in archived" :key="post.id" :post="post"/>
      </ul>
    </template>
  </section>
</template>

<style scoped lang="scss">
@use '../assets/page';
@use '../assets/heading';
@use '../assets/pictures';

.posts {
  margin: 0;
  padding: 0;
  list-style: none;
}

.heading .links {
  display: inline-flex;
  align-items: center;
  gap: 16px;
  margin-left: auto;
}

.subheading {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 24px;
  padding-bottom: 4px;
  font-size: var(--text-body);
  font-weight: 600;

  .count {
    @include heading.count-tag;
  }

  // Close under the posts it folds away from
  &.archive {
    margin-top: 8px;
    padding-top: 12px;
  }

  &.archive .text-button {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    font-weight: 600;
    color: var(--secondary);
  }

  // Folded as Behind the episode's parts are
  .chevron {
    width: 10px;
    height: 10px;
    color: var(--muted);
    transition: transform 0.15s ease-out;

    &.open {
      transform: rotate(90deg);
    }

    @media (prefers-reduced-motion: reduce) {
      transition: none;
    }
  }
}

.archived {
  opacity: 0.8;
}

// The latest: its cover at the left, its words at the right; one column on phones
.latest {
  display: grid;
  gap: 24px;
  align-items: center;
  padding-bottom: 8px;

  &.covered {
    grid-template-columns: 320px minmax(0, 1fr);
  }

  .cover {
    display: block;
    aspect-ratio: 16 / 9;
    @include pictures.picture;

    img {
      display: block;
      width: 100%;
      height: 100%;
      object-fit: cover;
    }
  }

  .kicker {
    font-size: var(--text-caption);
    line-height: 18px;
    font-weight: 600;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--accent-text);
  }

  h3 {
    margin-top: 4px;
    font-size: var(--text-section);
    line-height: 26px;
    font-weight: 600;
    letter-spacing: -0.01em;
    text-wrap: balance;

    a:hover {
      color: var(--accent-text);
    }
  }

  .summary {
    margin-top: 6px;
    color: var(--secondary);
    text-wrap: pretty;
  }

  .meta {
    display: flex;
    gap: 12px;
    margin-top: 8px;
    font-size: var(--text-small);
    color: var(--muted);
    font-variant-numeric: tabular-nums;
  }
}

// None yet: a quiet box with where to start, where the latest would be
.first {
  display: grid;
  justify-items: start;
  gap: 8px;
  padding: 32px;
  color: var(--secondary);
  background: var(--surface);
  border-radius: var(--radius-lg);

  .lead {
    font-size: var(--text-section);
    font-weight: 600;
    line-height: 26px;
    color: var(--ink);
  }

  .button {
    margin-top: 4px;
  }
}

@media (max-width: 640px) {
  .latest.covered {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
