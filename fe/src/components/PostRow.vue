<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import { src, srcset } from '@/images'
import { type PostItem, postDate, postDay } from '@/posts'
import { useLocale } from '@/useLocale'
import { scoreText } from '@/votes'

// A post in a list: its title, which opens it, its summary, when it's from and its score, its cover at the right. As
// the Episodes page's rows, under rules that line up from row to row.
const props = defineProps<{
  post: PostItem
  // Who wrote it, where the list is of several writers' posts
  author?: string | null
}>()

const { t, dateLocale, path } = useLocale()

const date = computed(() => postDate(props.post))
</script>

<template>
  <li class="post-row" :class="{ covered: !!post.cover }">
    <div class="text" :lang="post.language">
      <p class="title">
        <RouterLink v-if="post.path" :to="path(post.path)">{{ post.title }}</RouterLink>
        <span v-else>{{ post.title }}</span>
      </p>
      <p v-if="post.summary" class="summary">{{ post.summary }}</p>
    </div>
    <p class="meta">
      <span v-if="author">{{ author }}</span>
      <time v-if="date" :datetime="date">{{ postDay(date, dateLocale) }}</time>
      <span v-if="post.votes.score" class="score" :title="t('posts.scoreTitle')">{{ scoreText(post.votes.score) }}</span>
    </p>
    <span v-if="post.cover" class="cover" aria-hidden="true">
      <img :src="src(post.cover, 320)" :srcset="srcset(post.cover)" sizes="96px" alt="" loading="lazy">
    </span>
  </li>
</template>

<style scoped lang="scss">
@use '../assets/pictures';

// Its words, then when; its cover at the right, a 16:9 thing on the scale's 96 px
.post-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 160px;
  grid-template-areas: 'text meta';
  column-gap: 24px;
  align-items: start;
  padding: 14px 0;

  & + & {
    border-top: 1px solid var(--rule);
  }

  &.covered {
    grid-template-columns: minmax(0, 1fr) 160px 96px;
    grid-template-areas: 'text meta cover';
  }
}

.text {
  grid-area: text;
  min-width: 0;
}

.title {
  font-size: var(--text-lead);
  line-height: 24px;
  font-weight: 600;
  letter-spacing: -0.01em;
  text-wrap: pretty;

  a:hover {
    color: var(--accent-text);
  }
}

.summary {
  margin-top: 4px;
  font-size: var(--text-body);
  line-height: 22px;
  color: var(--secondary);
  text-wrap: pretty;
}

// When it's from, and its score, a line each, at the right of its words
.meta {
  grid-area: meta;
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  font-size: var(--text-small);
  line-height: 24px;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
  text-align: right;

  .score {
    line-height: 20px;
    font-weight: 600;
    color: var(--secondary);
  }
}

.cover {
  grid-area: cover;
  display: block;
  aspect-ratio: 16 / 9;
  margin-top: 2px;
  @include pictures.picture;

  img {
    display: block;
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
}

// Phones: its words, then when, its cover above them
@media (max-width: 640px) {
  .post-row,
  .post-row.covered {
    grid-template-columns: minmax(0, 1fr) 72px;
    grid-template-areas: 'text cover' 'meta cover';
    row-gap: 4px;
  }

  .post-row:not(.covered) {
    grid-template-areas: 'text text' 'meta meta';
  }

  .meta {
    flex-direction: row;
    gap: 12px;
    justify-content: flex-start;
    line-height: 20px;
    text-align: left;
  }
}
</style>
