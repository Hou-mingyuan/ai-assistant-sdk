<template>
  <canvas ref="surface" class="effort-matrix" :class="{ active }" aria-hidden="true" />
</template>

<script lang="ts">
const rows = 5;
const flashMs = 1450;
const waveMs = 4000;
function smooth(value: number) {
  const t = Math.max(0, Math.min(1, value));
  return t * t * (3 - 2 * t);
}

function noise(row: number, col: number, channel: number) {
  let seed =
    Math.imul(row + 1, 0x9e3779b1) ^
    Math.imul(col + 1, 0x85ebca77) ^
    Math.imul(channel + 1, 668265263);
  seed = Math.imul(seed ^ (seed >>> 15), 625341585);
  return ((seed ^ (seed >>> 13)) >>> 0) / 4294967296;
}

function makeGrid(width: number, height: number, dpr: number) {
  const gap = Math.max(1, Math.round(dpr));
  const pad = Math.max(1, Math.round(dpr / 2));
  const size = Math.max(1, Math.floor((height - 2 * pad - (rows - 1) * gap) / rows));
  const cols = Math.max(1, Math.floor((width + gap) / (size + gap)));
  const left = Math.floor((width - cols * size - (cols - 1) * gap) / 2);
  const top = Math.floor((height - rows * size - (rows - 1) * gap) / 2);
  return Array.from({ length: rows * cols }, (_, index) => {
    const col = index % cols,
      row = Math.floor(index / cols);
    const x = col / Math.max(1, cols - 1);
    const path = new Path2D();
    path.roundRect(
      left + col * (size + gap),
      top + row * (size + gap),
      size,
      size,
      Math.min(size / 2, dpr),
    );
    const cluster = Math.min(8, Math.floor(x * 9));
    const strength = 0.4 * noise(row, cluster, 6) + 0.6 * noise(row, col, 7);
    return {
      path,
      opacity: smooth((x - 0.05) / 0.7),
      entry: flashMs * (0.31 * (1 - x) + 0.055 * noise(row, col, 4)),
      period: flashMs * (0.92 + 0.16 * noise(row, col, 3)),
      delay: flashMs * (0.21 + 0.95 * noise(row, col, 2)),
      glint: 0.38 + 0.22 * noise(row, col, 1),
      phase: x + row * 0.03 + noise(row, col, 5) * 0.05,
      wave: 0.04 + 0.92 * smooth((strength - 0.46) / 0.12),
    };
  });
}
</script>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
const props = defineProps<{ active: boolean; accent: string }>();
// Theme presets supply the same six-digit accent used by the composer.
const palette = computed(() => {
  const rgb = Number.parseInt(props.accent.slice(1), 16);
  const channels = [(rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255];
  return Array.from({ length: 256 }, (_, level) => {
    const tint = (0.55 * level) / 255;
    return 'rgb(' + channels.map((c) => Math.round(c + (255 - c) * tint)).join(',') + ')';
  });
});
const surface = ref<HTMLCanvasElement>();
let ctx: CanvasRenderingContext2D | null = null;
let cells: ReturnType<typeof makeGrid> = [];
let frame = 0,
  start = 0,
  elapsed = 0,
  stopped = -Infinity;
let resize: ResizeObserver;
let motion: MediaQueryList;

function paint(now: number) {
  if (!ctx) return;
  elapsed = Math.max(0, now - start);
  ctx.clearRect(0, 0, ctx.canvas.width, ctx.canvas.height);
  const colors = palette.value;
  for (const cell of cells) {
    const age = elapsed - cell.entry;
    if (!cell.opacity || (!motion.matches && age < 0)) continue;
    let light = 0,
      alpha = cell.opacity;
    if (!motion.matches) {
      const front = Math.min(1, age / 150);
      alpha *= smooth(front);
      const flash = (Math.max(0, elapsed - cell.delay) % cell.period) / cell.period;
      const rise = smooth((flash - 0.14) / 0.06);
      const fall = 1 - smooth((flash - 0.34) / 0.66);
      light = cell.glint * rise * fall;
      const ignite = 0.9 * (front < 0.3 ? smooth(front / 0.3) : 1 - smooth((front - 0.3) / 0.7));
      light += (1 - light) * ignite;
      const wave = (elapsed / waveMs + cell.phase) % 1;
      light += (1 - light) * 0.95 * cell.wave * Math.max(0, 1 - Math.abs(wave - 0.03) / 0.03);
    }
    ctx.globalAlpha = alpha;
    ctx.fillStyle = colors[Math.round(light * 255)];
    ctx.fill(cell.path);
  }
  ctx.globalAlpha = 1;
}
function tick(now: number) {
  paint(now);
  frame = requestAnimationFrame(tick);
}
function update() {
  cancelAnimationFrame(frame);
  if (!ctx) return;
  const now = performance.now();
  if (!props.active) {
    stopped = now;
    return;
  }
  start = now - (now - stopped < 150 ? elapsed : 0);
  paint(now);
  if (!motion.matches) frame = requestAnimationFrame(tick);
}
onMounted(() => {
  const el = surface.value!;
  ctx = el.getContext('2d');
  if (!ctx) return;
  motion = matchMedia('(prefers-reduced-motion: reduce)');
  motion.addEventListener('change', update);
  resize = new ResizeObserver(() => {
    const rect = el.getBoundingClientRect(),
      dpr = window.devicePixelRatio || 1;
    el.width = Math.round(rect.width * dpr);
    el.height = Math.round(rect.height * dpr);
    cells = makeGrid(el.width, el.height, dpr);
    if (props.active) paint(performance.now());
  });
  resize.observe(el);
  update();
});
watch(() => props.active, update);
watch(palette, () => {
  if (props.active && motion?.matches) paint(performance.now());
});
onBeforeUnmount(() => {
  cancelAnimationFrame(frame);
  resize?.disconnect();
  motion?.removeEventListener('change', update);
});
</script>

<style scoped>
.effort-matrix {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  border-radius: inherit;
  pointer-events: none;
  opacity: 0;
  transition: opacity 150ms ease-out;
}
.effort-matrix.active {
  opacity: 1;
}
@media (prefers-reduced-motion: reduce) {
  .effort-matrix {
    transition: none;
  }
}
</style>
