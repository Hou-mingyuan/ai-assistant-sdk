<template>
  <div class="effort-matrix" aria-hidden="true">
    <i v-for="(cell, index) in cells" :key="index" :style="cell" />
  </div>
</template>

<script setup lang="ts">
// Five rows of stationary tiles. Each tile pulses locally, with a second highlight
// staggered across the columns so a wave can pass over the grid.
const columns = 46;
const cells = Array.from({ length: columns * 5 }, (_, i) => {
  const col = i % columns;
  const row = Math.floor(i / columns);
  const seed = Math.sin((col + 1) * 73.17 + (row + 1) * 19.63) * 4375.31;
  const variation = seed - Math.floor(seed);
  const across = col / (columns - 1);
  return {
    '--entry-delay': ((1 - across) * 0.31 + variation * 0.07).toFixed(3) + 's',
    '--glint': (45 + variation * 38).toFixed(1) + '%',
    '--pulse-delay': (-variation * 1.6).toFixed(2) + 's',
    '--pulse-period': (1.35 + variation * 0.25).toFixed(2) + 's',
    '--wave-delay': (-(col / columns + row * 0.017 + variation * 0.025) * 4).toFixed(2) + 's',
    '--wave-light': (0.18 + variation * 0.8).toFixed(2),
  };
});
</script>

<style scoped>
.effort-matrix {
  position: absolute;
  inset: 0;
  display: grid;
  grid-template-columns: repeat(46, 1fr);
  grid-template-rows: repeat(5, 1fr);
  gap: 1px;
  padding: 1px 0;
  box-sizing: border-box;
  overflow: hidden;
  border-radius: inherit;
  mask-image: linear-gradient(90deg, transparent 4%, #000 78%);
  pointer-events: none;
}
.effort-matrix i {
  position: relative;
  border-radius: 1px;
  background: var(--effort-accent);
  animation:
    tile-arrive 340ms ease-out var(--entry-delay) backwards,
    tile-pulse var(--pulse-period) ease-in-out var(--pulse-delay) infinite;
}
.effort-matrix i::before {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  opacity: 0;
  background: #fff3e7;
  animation: tile-ignite 410ms ease-out var(--entry-delay) both;
}
.effort-matrix i::after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  background: #ffeadf;
  opacity: 0;
  animation: tile-wave 4s linear var(--wave-delay) infinite;
}
@keyframes tile-arrive {
  from {
    opacity: 0;
    transform: scale(0.68);
  }
  to {
    opacity: 1;
    transform: scale(1);
  }
}
@keyframes tile-ignite {
  0%,
  100% {
    opacity: 0;
  }
  23% {
    opacity: 0.85;
  }
}
@keyframes tile-pulse {
  0%,
  45%,
  100% {
    background-color: var(--effort-accent);
  }
  21%,
  32% {
    background-color: color-mix(in srgb, var(--effort-accent) var(--glint), #ffe6ce);
  }
}
@keyframes tile-wave {
  0%,
  8%,
  100% {
    opacity: 0;
  }
  4% {
    opacity: var(--wave-light);
  }
}
@media (prefers-reduced-motion: reduce) {
  .effort-matrix i,
  .effort-matrix i::before,
  .effort-matrix i::after {
    animation: none;
  }
}
</style>
