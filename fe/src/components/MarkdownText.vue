<script setup lang="ts">
import { computed } from 'vue'
import { renderArticle, renderMarkdown } from '@/markdown'

// Summaries and comments; or, as an article, a post (Posts.kt): its paragraphs by blank lines, in a reading size
const props = defineProps<{ source: string, article?: boolean }>()

const html = computed(() => (props.article ? renderArticle(props.source) : renderMarkdown(props.source)))
</script>

<template>
  <div class="markdown" :class="{ article }" v-html="html"></div>
</template>

<style scoped lang="scss">

.markdown {
  max-width: 680px;
  color: var(--secondary);

  :deep(p), :deep(ul), :deep(ol), :deep(blockquote), :deep(pre) {
    margin: 0 0 12px;
  }

  > :deep(:last-child) {
    margin-bottom: 0;
  }

  // As the page's section headings, whatever their level in the text
  :deep(h1), :deep(h2), :deep(h3), :deep(h4), :deep(h5), :deep(h6) {
    margin: 20px 0 8px;
    font-size: var(--text-lead);
    line-height: 24px;
    font-weight: 600;
    color: var(--ink);
  }

  > :deep(:first-child) {
    margin-top: 0;
  }

  :deep(ul), :deep(ol) {
    padding-left: 20px;
  }

  :deep(li) {
    margin: 2px 0;
  }

  :deep(strong) {
    font-weight: 600;
    color: var(--ink);
  }

  :deep(a) {
    color: var(--ink);
    text-decoration: underline;
    text-decoration-color: var(--hairline);
    text-underline-offset: 2px;

    &:hover {
      color: var(--accent-text);
    }
  }

  :deep(code) {
    font-family: var(--font-mono);
    font-size: var(--text-small);
  }

  :deep(pre) {
    padding: 12px;
    overflow-x: auto;
    background: var(--surface);
    border-radius: var(--radius);
  }

  :deep(blockquote) {
    padding-left: 12px;
    border-left: 2px solid var(--hairline);
  }

  :deep(hr) {
    margin: 16px 0;
    border: 0;
    border-top: 1px solid var(--rule);
  }
}

// A post, to be read at length: a size up, more air between lines and paragraphs, headings by their level
.markdown.article {
  font-size: var(--text-lead);
  line-height: 28px;
  color: var(--ink);

  :deep(p), :deep(ul), :deep(ol), :deep(blockquote), :deep(pre), :deep(table) {
    margin: 0 0 20px;
  }

  :deep(h1), :deep(h2) {
    margin: 36px 0 12px;
    font-size: var(--text-section);
    line-height: 26px;
  }

  :deep(h3), :deep(h4), :deep(h5), :deep(h6) {
    margin: 28px 0 8px;
    font-size: var(--text-lead);
    line-height: 24px;
  }

  > :deep(:first-child) {
    margin-top: 0;
  }

  :deep(li) {
    margin: 4px 0;
  }

  :deep(code) {
    padding: 1px 4px;
    font-size: 0.875em;
    background: var(--surface);
    border-radius: var(--radius-xs);
  }

  :deep(pre) {
    padding: 16px;
    line-height: 22px;
    border: 1px solid var(--hairline);

    code {
      padding: 0;
      background: none;
    }
  }

  :deep(blockquote) {
    padding-left: 16px;
    color: var(--secondary);
    border-left-color: var(--accent);
  }

  // A picture as wide as the text, rounded as things are (_pictures.scss), with a hairline edge
  :deep(img) {
    display: block;
    max-width: 100%;
    height: auto;
    margin: 4px 0;
    border-radius: var(--radius);
    box-shadow: inset 0 0 0 1px rgb(0 0 0 / 6%);
  }

  :deep(table) {
    border-collapse: collapse;
    font-size: var(--text-body);
    line-height: 20px;
  }

  :deep(th), :deep(td) {
    padding: 6px 12px 6px 0;
    text-align: left;
    border-bottom: 1px solid var(--hairline);
  }

  :deep(hr) {
    margin: 32px 0;
  }
}

</style>
