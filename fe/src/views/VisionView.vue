<script setup lang="ts">
import { usePageMeta } from '@/seo'
import { useLocale } from '@/useLocale'

// Vision and strategy, at /vizija: Ogrodje's vision, mission and foundations, and the rules that keep its supporters
// from buying content. Its copy is Ogrodje's own, in Slovenian, written here rather than in the messages, as the privacy
// policy's is, and it stays Slovenian under /en, as the Events page's content does, with a line in English that says so.

const { t, locale } = useLocale()

usePageMeta(() => ({ description: t('vision.description') }))

const foundations = [
  { title: 'Zabavno in vzdržno.', text: 'Sproščeno ob mikrofonu in v mejah tega, kar ekipa zmore ob službah in družinah.' },
  { title: 'Strokovnjaki za strokovnjake in skupaj z njimi.', text: 'Voditelji, gostje in občinstvo so ljudje iz stroke.' },
  { title: 'Kvaliteta.', text: 'Temeljito in globoko, brez poenostavljanja. Raje manj epizod kot slabše.' },
  { title: 'Build to last.', text: 'Neodvisnost, arhiv, lastna platforma MetaOS in odločitve za več let.' },
]

const rules = [
  'Podporniki ne vplivajo na izbor gostov, tem in vprašanj.',
  'Gostovanja ni mogoče kupiti. Človek iz podjetja podpornika je gost samo po uredniški presoji.',
  'Podpora je vedno javno označena.',
  'Podatkov o članih ne prodajamo in ne delimo.',
  'Noben podpornik naj ne prinese več kot četrtine prihodkov.',
  'Podporo lahko zavrnemo.',
]
</script>

<template>
  <main class="content">
    <article class="vision" lang="sl">
      <header>
        <h1>Vizija in strategija</h1>
        <p class="meta">Vizija, poslanstvo in temelji</p>
        <p v-if="locale === 'en'" class="meta" lang="en">This page is in Slovenian.</p>
      </header>

      <section aria-labelledby="vision">
        <h2 id="vision">Vizija</h2>
        <p class="statement">
          Ogrodje je prostor, kjer slovenski tehnološki strokovnjaki povedo svojo zgodbo drugim strokovnjakom:
          neodvisno, poglobljeno in tako, da ostane.
        </p>
      </section>

      <section aria-labelledby="mission">
        <h2 id="mission">Poslanstvo</h2>
        <div class="body">
          <p class="lead-text">
            Dajemo mikrofon ljudem, ki tehnologijo gradijo, in njihove zgodbe povezujemo z ljudmi, ki se želijo učiti,
            sodelovati ali jih podpreti.
          </p>
          <p class="closing">Ogrodje so zgodbe, podcast in skupnost.</p>
        </div>
      </section>

      <section aria-labelledby="foundations">
        <h2 id="foundations">Temelji</h2>
        <div class="body">
          <ol class="rows">
            <li v-for="(foundation, index) in foundations" :key="foundation.title">
              <span class="number" aria-hidden="true">{{ index + 1 }}</span>
              <div>
                <h3>{{ foundation.title }}</h3>
                <p>{{ foundation.text }}</p>
              </div>
            </li>
          </ol>
          <p class="note">
            <strong>Brand povezuje ljudi in zgodbe.</strong>
            Podpornik in član ne kupita vsebine, ampak mesto v tem okviru.
          </p>
        </div>
      </section>

      <section aria-labelledby="independence">
        <h2 id="independence">Pravila neodvisnosti</h2>
        <div class="body">
          <p>
            Ta pravila so del vsake ponudbe in pogodbe. Brez njih pozornost občinstva izgubi vrednost tudi za
            podpornike.
          </p>
          <ul class="rows">
            <li v-for="rule in rules" :key="rule">
              <span class="mark" aria-hidden="true"/>
              <p>{{ rule }}</p>
            </li>
          </ul>
        </div>
      </section>
    </article>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';

// Each part is a heading beside what it says, under a rule, as the facts of a panel are; stacked on narrower screens
.vision {
  display: grid;
  max-width: var(--content-width);

  header {
    display: grid;
    gap: 6px;
    padding-bottom: 40px;
  }

  h1 {
    font-size: var(--text-page);
    line-height: 34px;
    font-weight: 600;
    letter-spacing: -0.02em;
  }

  .meta {
    color: var(--muted);
    font-size: var(--text-small);
    line-height: 20px;
  }

  section {
    display: grid;
    grid-template-columns: minmax(0, 240px) minmax(0, 1fr);
    gap: 16px 48px;
    padding: 32px 0 40px;
    border-top: 1px solid var(--rule);
  }

  h2 {
    font-size: var(--text-section);
    line-height: 26px;
    font-weight: 600;
    letter-spacing: -0.01em;
  }

  .body {
    display: grid;
    gap: 24px;
    max-width: 680px;
    font-size: var(--text-body);
    line-height: 22px;
  }

  // The vision, as large as the type goes: the one sentence the rest follows from
  .statement {
    max-width: 680px;
    font-size: var(--text-page);
    line-height: 34px;
    font-weight: 600;
    letter-spacing: -0.02em;
  }

  .lead-text {
    font-size: var(--text-section);
    line-height: 26px;
    letter-spacing: -0.01em;
  }

  .closing,
  .note strong {
    font-weight: 600;
  }

  .note {
    padding-top: 8px;
    color: var(--secondary);

    strong {
      color: var(--ink);
    }
  }

  // Rows under a rule each, as the lists' are
  .rows {
    padding: 0;
    list-style: none;
    border-bottom: 1px solid var(--rule);

    li {
      display: grid;
      grid-template-columns: 32px minmax(0, 1fr);
      gap: 0 8px;
      padding: 14px 0;
      border-top: 1px solid var(--rule);
    }

    h3 {
      font-size: var(--text-lead);
      line-height: 24px;
      font-weight: 600;
    }

    h3 + p {
      color: var(--secondary);
    }
  }

  .number {
    color: var(--muted);
    font-size: var(--text-lead);
    line-height: 24px;
    font-variant-numeric: tabular-nums;
  }

  // A rule's own mark, in line with its text's first line
  .mark {
    align-self: start;
    width: 6px;
    height: 6px;
    margin: 8px 0 0 4px;
    border-radius: 999px;
    background: var(--ink);
  }
}

@media (max-width: 800px) {
  .vision section {
    grid-template-columns: minmax(0, 1fr);
    padding: 24px 0 32px;
  }
}
</style>
