<script setup lang="ts">
import { onMounted } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { useSwitchLocalePath } from '#imports'
import { rememberLocale } from '@/localeChoice'
import { usePageMeta } from '@/seo'
import { useLocale } from '@/useLocale'

// The privacy policy, at ogrodje.si's old address of it, which Google's sign-in consent screen links to: in Slovenian
// at /zasebnost, and in English at /en/zasebnost, each linking to the other, as the old site had them one after the
// other on one page. Its text is written in each language here, not in the messages, as it's legal text. What it says
// has to follow what MetaOS does with people's data, e.g. a new service that gets some of it, or a new thing kept in
// the browser, in both languages. Each links to the other, named in its own language, as the language switch names them.

const { t, locale } = useLocale()
const switchLocalePath = useSwitchLocalePath()
const route = useRoute()
const router = useRouter()

usePageMeta(() => ({ description: t('privacy.description') }))

// The English policy was #en of the Slovenian page, as links to it may still say
onMounted(() => {
  if (locale.value === 'sl' && route.hash === '#en') void router.replace(switchLocalePath('en'))
})
</script>

<template>
  <main class="content">
    <article v-if="locale === 'sl'" class="policy" lang="sl" aria-labelledby="policy">
      <header>
        <h1 id="policy">Politika zasebnosti</h1>
        <p class="meta">
          Velja od 21. decembra 2026.
          <RouterLink class="link" :to="switchLocalePath('en')" hreflang="en" lang="en" @click="rememberLocale('en')">
            In English
          </RouterLink>
        </p>
      </header>

      <p>
        Ta politika opisuje, katere osebne podatke Ogrodje obdeluje na spletni strani
        <a class="link" href="https://ogrodje.si">ogrodje.si</a>, ki jo poganja MetaOS, naše orodje za pripravo in
        upravljanje epizod, ob prijavi vanjo in v e-pošti Ogrodja.
      </p>

      <h2>Spletna stran ogrodje.si</h2>
      <p>Ne uporabljamo oglasov ali piškotkov za sledenje.</p>
      <p>
        Stran in MetaOS tečeta na strežnikih, ki jih upravlja Ogrodje. Pred njimi je Cloudflare, ki strani pošilja iz
        svojega omrežja in kot vsak spletni strežnik beleži tehnične podatke o zahtevah (na primer IP naslov in vrsto
        brskalnika). Slike epizod in ljudi ter logotipi naših podpornikov in organizatorjev na strani Dogodki se nalagajo
        z <a class="link" href="https://media.ogrodje.si">media.ogrodje.si</a>, naše shrambe v Google Cloud Storage,
        prav tako prek Cloudflara.
      </p>
      <p>
        <strong>Delovanje strani.</strong> Za spremljanje napak in hitrosti uporabljamo Sentry (Functional Software,
        Inc.). Njegova skripta v brskalniku in strežniki MetaOS mu sporočajo napake ter del nalaganj strani in zahtev:
        naslov strani, brskalnik in sistem, kaj je šlo narobe in kaj se je zgodilo pred tem. Ne shrani vašega IP
        naslova in ne ve, kdo ste, v vašem brskalniku pa ne shrani ničesar, ne piškotkov ne drugih podatkov. Podatke
        hrani v ZDA.
      </p>
      <p>
        <strong>V brskalniku.</strong> Brez prijave stran sama v vašem brskalniku shrani le jezik, ki ste ga izbrali, in ali ste
        vklopili način 1337, da se njene strani naslednjič odprejo tako. Ko se prijavite,
        si strežnik za prijavo vašo prijavo zapomni v piškotku. Članom ekipe stran shrani še, da so bili prijavljeni
        (da ob vrnitvi ne utripa), in kdaj so nazadnje odprli posamezno epizodo, da vidijo, kaj je novega. Ti podatki
        ne zapustijo vaše naprave.
      </p>

      <h2>Prijava</h2>
      <p>
        Prijavite se prek našega strežnika za prijavo
        (<a class="link" href="https://metaos-auth.ogrodje.si">metaos-auth.ogrodje.si</a>), z Google ali Discord
        računom. Kdor se prijavi s preverjenim e-poštnim naslovom, postane član Ogrodja: vidi epizode v pripravi in
        ideje, glasuje o idejah in ureja svoj profil. Dostop do dela ekipe, do razprav, datotek, zgodovine in
        podobnega, članu ročno odobri skrbnik.
      </p>
      <p>
        <strong>Kaj prejmemo.</strong> Ob prijavi z Google računom prejmemo vaše ime, e-poštni naslov in identifikator
        Google računa. Ob prijavi z Discord računom prejmemo uporabniško ime, prikazno ime, e-poštni naslov in
        identifikator računa.
      </p>
      <p>
        <strong>Zakaj.</strong> Podatke uporabimo za prijavo, za odobritev dostopa ekipi in da vašo prijavo po
        preverjenem e-poštnem naslovu povežemo z osebo v naši evidenci gostov in sodelavcev.
      </p>
      <p>
        <strong>Kaj hranimo o članih.</strong> Vaš račun pri strežniku za prijavo (ime, uporabniško ime, e-poštni
        naslov in identifikatorje računov, s katerimi se prijavljate) in isti račun v MetaOS, povezan z vašo osebo,
        ko je ta v naši evidenci. Hranimo vaše glasove o idejah, pri katerih vidi, kdo je glasoval, le ekipa, in kar
        sami spremenite na svojem profilu: opis, povezave in sliko, ki so javni na strani vaše osebe. Če vam ekipa
        vklopi pisanje, hranimo vaše zapise: osnutke vidite le vi, objavljeni pa so javni na vašem naslovu
        (ogrodje.si/people/…) in v njegovem viru RSS, dokler jih ne umaknete ali izbrišete. Hranimo tudi glasove o zapisih,
        pri katerih vidi, kdo je glasoval, le ekipa. Prijava velja 30 dni brez uporabe in največ 90 dni. Vsako spremembo v MetaOS, tudi glas ali spremembo profila, zabeležimo skupaj
        s tem, kdo jo je naredil, in komentarje, ki jih napiše ekipa.
      </p>
      <p>
        <strong>Google Drive.</strong> Do vašega Google Drive, e-pošte ali drugih podatkov v vašem Google računu ne
        dostopamo. Dokumente Ogrodja v Google Drive MetaOS ureja prek ločenega Google računa Ogrodja, ki ima dostop le
        do map, ki jih z njim delimo.
      </p>
      <p>
        Uporaba podatkov, ki jih MetaOS prejme prek Google API-jev, je skladna s
        <a class="link" href="https://developers.google.com/terms/api-services-user-data-policy" hreflang="en">Google
        API Services User Data Policy</a>, vključno z zahtevami Limited Use.
      </p>

      <h2>E-pošta Ogrodja</h2>
      <p>
        Ogrodje si dopisuje tudi z naslova <a class="link" href="mailto:iva.ogrodje@gmail.com">iva.ogrodje@gmail.com</a>,
        Googlovega računa Ogrodja, ki ga uporablja MetaOS.
      </p>
      <p>
        <strong>Kaj obdelujemo.</strong> Sporočila, ki jih izmenjate s tem naslovom: pošiljatelja, prejemnike, zadevo,
        datum, besedilo in imena priponk.
      </p>
      <p>
        <strong>Zakaj.</strong> Za dogovarjanje z gosti in sodelavci, na primer o snemanju epizod. MetaOS sporočila bere
        ter v imenu Ogrodja pripravlja in pošilja odgovore; pri tem lahko ekipa uporablja orodja umetne inteligence, na
        primer Claude.
      </p>
      <p>
        <strong>Kje.</strong> Sporočila hrani Gmail. Tudi zanje velja, da je uporaba podatkov, ki jih MetaOS prejme
        prek Google API-jev, skladna z zahtevami Limited Use.
      </p>

      <h2>Discord</h2>
      <p>
        V Ogrodjevem strežniku na Discordu delujeta naša bota: Iva, ki je MetaOS, in Elysium, ki ekipi pomaga pri
        razvoju. Iva vas prepozna po Discord računu, s katerim se prijavljate, in ukaze izvede kot vi, z dostopom, ki
        ga imate v MetaOS; kdor ni član ekipe, dobi le, kar je javno, na primer dogodke. Elysium sprejema naloge le od
        članov ekipe, ki jih pozna po identifikatorju njihovega Discord računa.
      </p>
      <p>
        <strong>Kaj obdelujemo.</strong> Ukaze, ki jih uporabite, in kar vpišete vanje; sporočila članov ekipe v
        nitih epizod v forumu ekipe, ki jih Iva shrani kot njihove komentarje v MetaOS (in komentarje iz MetaOS objavi
        v nitih); ter sporočila v forumu nalog za Elysium. Članom ekipe Iva v strežniku dodeli vlogo ekipe.
      </p>
      <p>
        <strong>Zakaj.</strong> Da ekipa dela z MetaOS tudi v Discordu. Vprašanja Ivi (ukaz /ask) in naloge za
        Elysium obdela jezikovni model, ki ga ponuja OpenRouter oziroma ponudnik modela; vprašanju Iva doda podatke iz
        MetaOS, do katerih imate dostop.
      </p>
      <p>
        <strong>Kje.</strong> Sporočila in niti hrani Discord, kot vsa sporočila v strežniku; komentarji, ki jih Iva
        shrani v MetaOS, so kot vsi drugi komentarji, z zabeleženim, da so bili napisani na Discordu.
      </p>

      <h2>Slike epizod</h2>
      <p>
        Ekipa lahko osnutke slik epizode (sličic, spletne slike in naslovnice) pripravi z modelom za slike.
      </p>
      <p>
        <strong>Kaj obdelujemo.</strong> Avatarje gostov epizode, ki so že na strani njihove osebe, ter naslov
        epizode in imena gostov.
      </p>
      <p>
        <strong>Zakaj.</strong> Da ekipa hitreje pripravi slike epizode. Osnutek objavimo šele, ko ga ekipa izbere za
        sliko epizode.
      </p>
      <p>
        <strong>Kje.</strong> Fotografije in besedilo obdela Googlov model Nano Banana prek OpenRouterja (OpenRouter,
        Inc., ZDA). Osnutke hranimo v zasebnem vedru MetaOS pri Googlu v Frankfurtu, kjer jih vidi le ekipa. Če ne
        želite, da vašo fotografijo uporabimo tako, nam pišite.
      </p>

      <h2>Komu posredujemo podatke</h2>
      <p>
        Osebnih podatkov ne prodajamo in jih ne uporabljamo za oglaševanje. MetaOS in strežnik za prijavo tečeta na
        strežnikih, ki jih upravlja Ogrodje. Pri prijavi sodelujeta Google oziroma Discord, ki ju izberete sami;
        e-pošto Ogrodja in naše datoteke hrani Google, zahteve na stran gredo prek Cloudflara, podatke o delovanju
        strani pa hrani Sentry v ZDA. Kar napišete v Ogrodjevem strežniku na Discordu, hrani Discord, vprašanja Ivi (prek
        OpenRouterja) in naloge za Elysium pa obdela ponudnik jezikovnega modela. Ko ekipa pripravlja osnutke slik
        epizode, fotografije gostov obdela Googlov model za slike prek OpenRouterja.
      </p>

      <h2>Hramba in vaše pravice</h2>
      <p>
        Račun člana hranimo, dokler ste član; ko nas prosite za izbris, ga izbrišemo s strežnika za prijavo in iz
        MetaOS. Zgodovino sprememb hranimo kot evidenco dela na epizodah, tudi ko račun izbrišemo. Podatke o delovanju
        strani Sentry hrani omejen čas in jih nato izbriše. Sporočila hranimo, dokler jih potrebujemo za
        sodelovanje z vami; na zahtevo jih izbrišemo.
      </p>
      <p>
        Imate pravico do dostopa do svojih podatkov, njihovega popravka ali izbrisa, omejitve obdelave in ugovora. Za
        uveljavljanje pravic ali vprašanja nam pišite na
        <a class="link" href="mailto:otobrglez@gmail.com">otobrglez@gmail.com</a>. Pritožbo lahko vložite tudi pri
        <a class="link" href="https://www.ip-rs.si">Informacijskem pooblaščencu</a>.
      </p>
      <p>O spremembah te politike bomo obvestili na tej strani.</p>
    </article>

    <article v-else class="policy" lang="en" aria-labelledby="policy">
      <header>
        <h1 id="policy">Privacy policy</h1>
        <p class="meta">
          Effective 21 December 2026.
          <RouterLink class="link" :to="switchLocalePath('sl')" hreflang="sl" lang="sl" @click="rememberLocale('sl')">
            V slovenščini
          </RouterLink>
        </p>
      </header>

      <p>
        This policy describes which personal data Ogrodje processes on the website
        <a class="link" href="https://ogrodje.si">ogrodje.si</a>, which MetaOS, the tool we prepare and manage episodes
        with, runs, when you sign in to it, and in Ogrodje’s email.
      </p>

      <h2>The ogrodje.si website</h2>
      <p>We don’t use ads or tracking cookies.</p>
      <p>
        The site and MetaOS run on servers managed by Ogrodje. In front of them is Cloudflare, which serves the pages
        from its network and, like any web server, logs technical request data (such as IP address and browser type).
        Pictures of episodes and people, and the logos of our supporters and of the organizers on the Events page, load
        from <a class="link" href="https://media.ogrodje.si">media.ogrodje.si</a>, our storage in Google Cloud Storage,
        through Cloudflare too.
      </p>
      <p>
        <strong>How the site works.</strong> We use Sentry (Functional Software, Inc.) to follow errors and speed: its
        script in the browser and MetaOS’s servers report errors and a share of page loads and requests: the page’s
        address, the browser and system, what failed and what led up to it. It doesn’t store your IP address or know
        who you are, and keeps nothing in your browser, neither cookies nor anything else. Sentry stores the data in
        the United States.
      </p>
      <p>
        <strong>In your browser.</strong> Without signing in, the site itself keeps only the language you chose, and whether
        you turned on 1337 mode, in your browser, so its pages open that way next time. Once you
        sign in, the sign-in server remembers your sign-in in a cookie. For the team, the site also keeps that they
        were signed in (so it doesn’t flicker when they come back) and when they last opened each episode, to show
        what’s new. None of it leaves your device.
      </p>

      <h2>Signing in</h2>
      <p>
        You sign in through our sign-in server
        (<a class="link" href="https://metaos-auth.ogrodje.si">metaos-auth.ogrodje.si</a>), with a Google or Discord
        account. Anyone who signs in with a verified email address becomes a member of Ogrodje: they see the episodes
        in the works and the ideas, vote on the ideas and keep their own profile. Access to the team’s work, its
        discussions, files, history and the like, an admin grants members by hand.
      </p>
      <p>
        <strong>What we receive.</strong> Signing in with Google gives us your name, email address and Google account
        ID. Signing in with Discord gives us your username, display name, email address and account ID.
      </p>
      <p>
        <strong>Why.</strong> We use them to sign you in, to grant the team’s access and to link your sign-in to a
        person in our records of guests and contributors by verified email address.
      </p>
      <p>
        <strong>What we keep about members.</strong> Your account at the sign-in server (name, username, email address
        and the IDs of the accounts you sign in with) and the same account in MetaOS, linked to the person you are,
        once they’re in our records. We keep your votes on ideas, whose voters only the team sees, and what you change
        on your profile yourself: your bio, links and picture, which are public on your person’s page. If the team turns
        writing on for you, we keep your posts: only you see their drafts, and the published ones are public at your
        address (ogrodje.si/people/…) and in its RSS feed until you unpublish or delete them. We also keep votes on posts,
        whose voters only the team sees. A sign-in lasts 30 days without use and 90 days at most. We record every change in MetaOS, a vote or a change to a profile too,
        together with who made it, and the comments the team writes.
      </p>
      <p>
        <strong>Google Drive.</strong> We don’t access your Google Drive, email or any other data in your Google
        account. MetaOS edits Ogrodje’s documents in Google Drive through a separate Ogrodje Google account, which can
        only access the folders shared with it.
      </p>
      <p>
        MetaOS’s use of information received from Google APIs adheres to the
        <a class="link" href="https://developers.google.com/terms/api-services-user-data-policy">Google API Services User
        Data Policy</a>, including the Limited Use requirements.
      </p>

      <h2>Ogrodje’s email</h2>
      <p>
        Ogrodje also writes from <a class="link" href="mailto:iva.ogrodje@gmail.com">iva.ogrodje@gmail.com</a>,
        Ogrodje’s Google account that MetaOS uses.
      </p>
      <p>
        <strong>What we process.</strong> The messages you exchange with that address: sender, recipients, subject,
        date, text and the names of attachments.
      </p>
      <p>
        <strong>Why.</strong> To arrange things with guests and contributors, such as recording episodes. MetaOS reads
        the messages and drafts and sends replies on Ogrodje’s behalf; the team may use AI tools, such as Claude, to do
        so.
      </p>
      <p>
        <strong>Where.</strong> Gmail stores the messages. MetaOS’s use of information received from Google APIs
        adheres to the Limited Use requirements for them too.
      </p>

      <h2>Discord</h2>
      <p>
        Our two bots work in Ogrodje’s Discord server: Iva, which is MetaOS, and Elysium, which helps the team develop
        it. Iva knows you by the Discord account you sign in with, and carries out your commands as you, with the
        access you have in MetaOS; anyone not on the team gets only what’s public, such as the events. Elysium takes
        tasks only from the team’s members, whom it knows by their Discord account’s ID.
      </p>
      <p>
        <strong>What we process.</strong> The commands you use and what you type into them; the team’s messages in the
        episodes’ threads in the team’s forum, which Iva saves as their comments in MetaOS (and posts MetaOS’s comments
        in the threads); and the messages in Elysium’s tasks forum. Iva gives the team’s members the team’s role in the
        server.
      </p>
      <p>
        <strong>Why.</strong> So that the team can work with MetaOS in Discord too. Questions to Iva (the /ask command)
        and tasks for Elysium are processed by a language model, through OpenRouter or the model’s provider; Iva adds
        to a question the data in MetaOS you have access to.
      </p>
      <p>
        <strong>Where.</strong> Discord stores the messages and threads, as it does every message in the server; the
        comments Iva saves in MetaOS are like any other comment, recorded as written in Discord.
      </p>

      <h2>Episodes’ pictures</h2>
      <p>
        The team may draft an episode’s pictures (its thumbnails, web picture and cover) with an image model.
      </p>
      <p>
        <strong>What we process.</strong> The avatars of the episode’s guests, which are on their person’s page
        already, and the episode’s title and its guests’ names.
      </p>
      <p>
        <strong>Why.</strong> So that the team makes the episode’s pictures sooner. A draft is published only once the
        team picks it as the episode’s picture.
      </p>
      <p>
        <strong>Where.</strong> Google’s Nano Banana model processes the photos and the text, through OpenRouter
        (OpenRouter, Inc., United States). We keep the drafts in MetaOS’s private bucket at Google in Frankfurt, where
        only the team sees them. If you’d rather your photo isn’t used this way, write to us.
      </p>

      <h2>Who we share data with</h2>
      <p>
        We don’t sell personal data or use it for advertising. MetaOS and the sign-in server run on servers managed by
        Ogrodje. Google or Discord, whichever you choose, take part in signing in; Google stores Ogrodje’s email and our
        files, requests to the site go through Cloudflare, and Sentry stores the data on how the site works, in the
        United States. What you write in Ogrodje’s Discord server Discord stores, and a language model’s provider
        processes questions to Iva (through OpenRouter) and tasks for Elysium. When the team drafts an episode’s
        pictures, Google’s image model processes its guests’ photos, through OpenRouter.
      </p>

      <h2>Retention and your rights</h2>
      <p>
        We keep a member’s account for as long as they’re a member; when you ask us to delete it, we delete it from the
        sign-in server and from MetaOS. The change history is kept as the record of work on episodes, also once an
        account is deleted. Sentry keeps the data on how the site works for a limited time, then deletes it. We keep
        messages for as long as we need them to work with you, and delete them on request.
      </p>
      <p>
        You have the right to access, correct or delete your data, to restrict its processing and to object to it. To
        use these rights or ask a question, write to
        <a class="link" href="mailto:otobrglez@gmail.com">otobrglez@gmail.com</a>. You can also lodge a complaint with
        the <a class="link" href="https://www.ip-rs.si/en/">Slovenian Information Commissioner</a>.
      </p>
      <p>We will announce changes to this policy on this page.</p>
    </article>
  </main>
</template>

<style scoped lang="scss">
@use '../assets/page';

.link {
  @include page.link;
}

// Running text, at its measure
.policy {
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

  .meta {
    color: var(--secondary);

    .link {
      margin-left: 8px;
    }
  }

  strong {
    font-weight: 600;
  }
}
</style>
