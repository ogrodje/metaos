import type { IconDefinition, IconName } from '@fortawesome/fontawesome-svg-core'

// 1337 mode, the hacker theme (assets/_leet.scss, under html.leet), which the footer's toggle (LeetToggle.vue) turns on
// and off, kept in this browser for the pages opened next; in localStorage, which may be off, e.g. in a private window

const KEY = 'metaos.leet'

/** A terminal's prompt, `>_`, cut out of a rounded square: Font Awesome's shape, so it sits beside the brands' icons */
export const faLeet: IconDefinition = {
  prefix: 'fas',
  iconName: 'leet' as IconName,
  icon: [512, 512, [], '', 'M96 32h320a64 64 0 0 1 64 64v320a64 64 0 0 1-64 64H96a64 64 0 0 1-64-64V96a64 64 0 0 1 64-64ZM112 186l70 70-70 70 40 40 110-110-110-110ZM280 326v52h120v-52Z'],
}

export function leetChosen(): boolean {
  try {
    return localStorage.getItem(KEY) === 'on'
  } catch {
    return false
  }
}

/** Turns it on or off on this page, and remembers it for the next ones */
export function setLeet(on: boolean) {
  document.documentElement.classList.toggle('leet', on)
  try {
    if (on) localStorage.setItem(KEY, 'on')
    else localStorage.removeItem(KEY)
  } catch {
    // Storage may be off: it holds for this page only
  }
}
