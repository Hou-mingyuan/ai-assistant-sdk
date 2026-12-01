<template>
  <span class="effort-caption" :aria-label="stops[Math.round(position)]">
    <span v-for="letter in layers" :key="letter.label" aria-hidden="true" :style="letter.style">{{
      letter.label
    }}</span>
  </span>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import type { EffortChoice } from '../utils/reasoningEffort';

const props = defineProps<{ stops: readonly EffortChoice[]; position: number }>();
const layers = computed(() =>
  props.stops.map((stop, level) => {
    // The current and adjacent labels share one slot. Their offsets reverse
    // continuously when the user changes direction halfway between two stops.
    const offset = Math.max(-1, Math.min(1, level - props.position));
    const distance = Math.abs(offset);
    return {
      label: stop[0].toUpperCase() + stop.slice(1),
      style: {
        transform: 'translateY(' + offset * 94 + '%)',
        opacity: 1 - distance,
        filter: 'blur(' + distance * 1.6 + 'px)',
        color:
          'color-mix(in srgb, var(--effort-accent) ' +
          (level / (props.stops.length - 1)) * 100 +
          '%, currentColor)',
      },
    };
  }),
);
</script>

<style scoped>
.effort-caption {
  display: inline-grid;
  align-items: center;
  overflow: hidden;
  vertical-align: middle;
  line-height: 1.35;
}
.effort-caption > span {
  grid-area: 1 / 1;
  text-align: left;
  white-space: nowrap;
  transition:
    transform 265ms cubic-bezier(0.2, 0.78, 0.22, 1),
    opacity 210ms ease-out,
    filter 200ms ease-out;
}
:global(.scrubbing) .effort-caption > span {
  transition: none;
}
@media (prefers-reduced-motion: reduce) {
  .effort-caption > span {
    transition: none;
  }
}
</style>
