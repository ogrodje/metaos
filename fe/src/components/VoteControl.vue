<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { errorMessage, graphql } from '@/graphql'
import { VOTE_ON_POST } from '@/posts'
import { useLocale } from '@/useLocale'
import { scoreText, toggled, type Vote, VOTE_ON_IDEA, type Votes, votersText } from '@/votes'

// An idea's vote buttons: ▲ its score ▼ stacked, on the Ideas page's rows, or Up and Down with their counts in a row, in
// its page's panel; a post's the same (Posts.kt). A click casts that vote, or takes it back when it's yours already; the
// score names who voted on hover. The votes come back with the answer, which the page takes; the live updates bring
// everyone else's.
const props = withDefaults(defineProps<{
  // The idea's ID, or the post's
  episodeId: string
  title: string
  votes: Votes
  layout: 'stacked' | 'row'
  on?: 'idea' | 'post'
}>(), { on: 'idea' })

const emit = defineEmits<{ voted: [votes: Votes] }>()

const { t } = useLocale()

// In a row, the shared small buttons (base.scss); stacked, bare arrows
const buttonClass = computed(() => (props.layout === 'row' ? 'button small' : undefined))

const bumped = ref(false)
watch(() => props.votes.score, () => {
  bumped.value = false
  requestAnimationFrame(() => { bumped.value = true })
})

const sending = ref(false)
const error = ref<string>()

async function vote(clicked: Exclude<Vote, 'NONE'>) {
  if (sending.value) return
  sending.value = true
  error.value = undefined
  try {
    const answer = await graphql<{ votes: Votes }>(props.on === 'post' ? VOTE_ON_POST : VOTE_ON_IDEA,
      { ref: props.episodeId, vote: toggled(props.votes.mine, clicked) })
    emit('voted', answer.votes)
  } catch (e) {
    error.value = errorMessage(e, t)
  } finally {
    sending.value = false
  }
}
</script>

<template>
  <div class="vote-control" :class="layout" :aria-busy="sending">
    <button class="up" :class="buttonClass" type="button" :aria-pressed="votes.mine === 'UP'" :aria-disabled="sending"
            :aria-label="t('votes.up', { title })" @click="vote('UP')">
      <svg viewBox="0 0 12 12" aria-hidden="true"><path d="M6 2l5 7H1z"/></svg>
      <span v-if="layout === 'row'" aria-hidden="true">{{ t('votes.upCount', { n: votes.up }) }}</span>
    </button>
    <span class="score" :class="{ zero: votes.score === 0, failed: !!error, bumped }" tabindex="0" :title="error ?? votersText(votes, t)"
          :aria-label="t('votes.score', { score: scoreText(votes.score), voters: votersText(votes, t) })">
      {{ scoreText(votes.score) }}
    </span>
    <button class="down" :class="buttonClass" type="button" :aria-pressed="votes.mine === 'DOWN'" :aria-disabled="sending"
            :aria-label="t('votes.down', { title })" @click="vote('DOWN')">
      <svg viewBox="0 0 12 12" aria-hidden="true"><path d="M6 10L1 3h10z"/></svg>
      <span v-if="layout === 'row'" aria-hidden="true">{{ t('votes.downCount', { n: votes.down }) }}</span>
    </button>
    <!-- Stacked, a row's column has no room for it: said, and on the score, in the accent -->
    <p v-if="error" class="error" :class="{ 'visually-hidden': layout === 'stacked' }" role="alert">{{ error }}</p>
  </div>
</template>

<style scoped lang="scss">

.vote-control {
  display: flex;
  align-items: center;
}

svg {
  width: 13.2px;
  height: 13.2px;
  fill: currentColor;
  transition: transform 0.15s ease-out;
}

@keyframes pop {
  40% { transform: scale(1.35); }
  100% { transform: scale(1); }
}

@keyframes bump {
  40% { transform: scale(1.3); }
  100% { transform: scale(1); }
}

.score {
  font-size: var(--text-small);
  line-height: 20px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  cursor: default;

  &.bumped {
    animation: bump 0.3s ease-out;
  }

  &.zero {
    color: var(--muted);
    font-weight: 500;
  }

  // The vote didn't go through
  &.failed {
    color: var(--accent-text);
  }
}

.error {
  font-size: var(--text-caption);
  line-height: 18px;
  color: var(--accent-text);
}

// Your vote, chosen, in the accent's wash, as what's chosen in a list is; over either layout's own
.vote-control button[aria-pressed='true'] {
  color: var(--accent-text);
  background: var(--accent-wash);

  svg {
    animation: pop 0.3s ease-out;
  }
}

.vote-control button:hover svg {
  transform: scale(1.15);
}

.vote-control button:active svg {
  transform: scale(0.9);
}

@media (prefers-reduced-motion: reduce) {
  svg,
  .score.bumped {
    transition: none;
    animation: none;
  }

  .vote-control button[aria-pressed='true'] svg,
  .vote-control button:hover svg,
  .vote-control button:active svg {
    animation: none;
    transform: none;
  }
}

.vote-control button[aria-disabled='true'] {
  cursor: progress;
}

// On the Ideas page's rows: ▲ score ▼ in a column, each arrow an icon link's width
.stacked {
  flex-direction: column;

  button {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: var(--icon-link);
    height: 24px;
    padding: 0;
    color: var(--muted);
    background: none;
    border: 0;
    border-radius: var(--radius-sm);
    cursor: pointer;

    &:hover {
      color: var(--ink);
      background: var(--hover);
    }
  }
}

// In the idea's panel: Up and Down with their counts, as small buttons, the score at the end
.row {
  flex-wrap: wrap;
  gap: 8px;

  button {
    font-variant-numeric: tabular-nums;

    &[aria-pressed='true'] {
      border-color: transparent;
    }
  }

  .score {
    order: 3;
    margin-left: auto;
    font-size: var(--text-lead);
    line-height: 24px;
  }

  .error {
    order: 4;
    flex-basis: 100%;
  }
}
</style>
