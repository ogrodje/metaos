<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import { faLeet, leetChosen, setLeet } from '@/leet'
import { useLocale } from '@/useLocale'

// The footer's switch for 1337 mode. Off as the server renders it, which every visitor gets the same; on once the page
// is hydrated, for whoever chose it in this browser. Its tooltip shows at once, also on keyboard focus, unlike a title.

const { t } = useLocale()
const on = ref(false)
const label = computed(() => t(on.value ? 'app.leetOff' : 'app.leetOn'))

onMounted(() => {
  on.value = leetChosen()
  if (on.value) setLeet(true)
})

function toggle() {
  on.value = !on.value
  setLeet(on.value)
}
</script>

<template>
  <button type="button" class="icon-link leet-toggle" :aria-pressed="on" :aria-label="label" :data-tip="label" @click="toggle">
    <FontAwesomeIcon :icon="faLeet"/>
  </button>
</template>

<style scoped lang="scss">
.leet-toggle {
  position: relative;
  padding: 0;
  border: 0;
  background: none;
  font: inherit;
  cursor: pointer;

  &:hover {
    background: var(--hover);
  }

  &[aria-pressed='true'] {
    color: var(--accent-text);
  }

  // Its tooltip, above it, right-aligned, as it's the footer's last
  &::after {
    content: attr(data-tip);
    position: absolute;
    bottom: calc(100% + 8px);
    right: 0;
    padding: 6px 10px;
    border-radius: var(--radius-sm);
    background: var(--ink);
    color: #FFFFFF;
    font-size: var(--text-caption);
    line-height: 16px;
    white-space: nowrap;
    opacity: 0;
    transform: translateY(4px);
    pointer-events: none;
    transition: opacity .12s, transform .12s;
  }

  &:hover::after,
  &:focus-visible::after {
    opacity: 1;
    transform: none;
  }
}
</style>
