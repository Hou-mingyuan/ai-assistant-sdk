import { defineAsyncComponent } from 'vue';

export { default as ColorThemeSwitcher } from '../components/ColorThemeSwitcher.vue';
export { useCommandPalette, type UseCommandPaletteOptions } from '../composables/useCommandPalette';
export type { CommandItem } from '../types/command-palette';

// The icon library and command list are only needed when the user opens the palette.
export const CommandPalette: typeof import('../components/CommandPalette.vue').default =
  defineAsyncComponent(() => import('../components/CommandPalette.vue'));
