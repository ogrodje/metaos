<script setup lang="ts">
import { usePageMeta } from '@/seo'
import { useLocale } from '@/useLocale'

// Instructions and preparation for guests, at /navodila (OG-100): what a guest of Ogrodje is good to know before the
// recording. Its copy is Ogrodje's own, in Slovenian, written here rather than in the messages, as the vision's is, and
// it stays Slovenian under /en, with a line in English that says so.

const { t, locale } = useLocale()

usePageMeta(() => ({ description: t('instructions.description') }))
</script>

<template>
  <main class="content">
    <article class="guide" lang="sl">
      <header>
        <h1>Navodila in priprava gosta 🐝</h1>
        <p v-if="locale === 'en'" class="meta" lang="en">This page is in Slovenian.</p>
      </header>

      <p>Pozdravljeni!</p>
      <p>
        Pred vami so izbrana in prilagojena navodila za goste Ogrodja. Navodila so nastala iz izkušenj, ki smo jih zbrali
        med snemanjem in oblikovanjem naših epizod in so namenjena <strong>vsem gostom</strong> kot preprosto ogrodje za
        lepšo izkušnjo in lažjo izvedbo vrhunskega snemanja.
      </p>

      <h2>Splošna navodila</h2>
      <ol>
        <li>
          Predhodno povejte, o katerih temah ne želite komunicirat.
          <ul>
            <li>
              Počutite se udobno ob zavračanju vprašanj ali tem, v kolikor menite, da na zanje potrebovali dodatno
              potrditev oziroma bi slednja lahko kršila pravila / pogodbe (NDA) ipd.
            </li>
          </ul>
        </li>
        <li>
          Gostitelji in sogostitelji predstavljajo svoje znanje a hkrati predstavljajo tudi poslušalce oziroma gledalce.
          <ul>
            <li>
              Ne obremenjujte se s stopnjo znanja javnosti. Naloga gostiteljev in sogostiteljev je, spremljanje in
              spreminjanje "globine" pogovora in strokovnosti.
            </li>
            <li>
              V kolikor menite, da je vprašanje "preenostavno" je verjetno namen le-tega želja po dodatni ali poglobljeni
              razlagi.
            </li>
          </ul>
        </li>
        <li>
          Komunicrajte v jeziku stroke in ne bojte se uporabljati tujk.
          <ul>
            <li>
              Slovenjenje izrazov ali terminov pogosto zmede tako gosta kot javnost, zato predlagamo, da uporabljate
              jezik stroke in termine, ki so vam domači in blizu.
            </li>
            <li>Ogrodje je tehnični podcast in namenjen tehnični javnosti.</li>
            <li>Jezik Ogrodja je slovenščina, razen izjemoma v epizodah Borderless, kjer je jezik angleščina.</li>
          </ul>
        </li>
        <li>
          Ogrodje je pogovorna oddaja.
          <ul>
            <li>Izogibamo se vsebinskemu urednikovanju in post-produkciji v obliki moderiranja ali "rezanja".</li>
            <li>Vračanje vprašanj ali poglobljene razprave so zelo zaželjene in dobrodošle.</li>
          </ul>
        </li>
        <li>Preklinjanje je dovoljeno ni pa zaželjeno.</li>
        <li>
          Med snemanjem bodo nastale fotografije in ostali A/V izdelki, ki bodo uporabljeni za izdelavo in promocijo
          epizdo.
        </li>
      </ol>

      <h2>Tehnična navodila</h2>
      <ol class="icons">
        <li><span aria-hidden="true">🎙️</span> Poskušajte biti na konstantnem odmiku od mikrofona - <code>10cm</code> (človeška pest)</li>
        <li>
          <span aria-hidden="true">📵</span> Telefon prosimo izključite.
          <a class="link" href="https://en.wikipedia.org/wiki/Airplane_mode" hreflang="en" lang="en">Airplane mode</a>
          je dovolj.
        </li>
        <li>
          <span aria-hidden="true">⏳</span> Naloga gostitelja je spremljanje <strong>ure</strong>. Klasične epizode so
          dolge 90 minut.
        </li>
        <li>
          <span aria-hidden="true">🚽</span> Pred pričetkom snemanje obiščite toaleto. V kolikor morate med snemanjem na
          toaleto prosimo to naredite po "vsebinski prekinitivi" (pred naslednjim vprašanjem, ipd...)
        </li>
      </ol>

      <h3>Meta</h3>
      <ul>
        <li>Različica: 1.3.</li>
        <li>Zadnja posodobitev: November 2025.</li>
      </ul>
    </article>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';

.link {
  @include page.link;
}

// Running text, at its measure
.guide {
  display: grid;
  gap: 12px;
  max-width: 680px;
  font-size: var(--text-body);
  line-height: 22px;

  header {
    display: grid;
    gap: 6px;
    padding-bottom: 8px;
  }

  h1 {
    font-size: var(--text-page);
    line-height: 34px;
    font-weight: 600;
    letter-spacing: -0.02em;
  }

  h2 {
    padding-top: 16px;
    font-size: var(--text-section);
    line-height: 26px;
    font-weight: 600;
    letter-spacing: -0.01em;
  }

  h3 {
    padding-top: 8px;
    font-size: var(--text-lead);
    line-height: 24px;
    font-weight: 600;
  }

  .meta {
    color: var(--muted);
    font-size: var(--text-small);
    line-height: 20px;
  }

  ol,
  ul {
    display: grid;
    gap: 12px;
    padding-left: 24px;
  }

  li > ul {
    gap: 6px;
    padding-top: 6px;
    color: var(--secondary);
  }

  .icons {
    padding-left: 0;
    list-style: none;
  }

  code {
    font-family: var(--font-mono);
  }
}
</style>
