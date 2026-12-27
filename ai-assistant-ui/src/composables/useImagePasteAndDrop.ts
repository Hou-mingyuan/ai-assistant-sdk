import { computed, getCurrentScope, onScopeDispose, ref, shallowRef } from 'vue';
import type { Ref, ComputedRef } from 'vue';

export interface UseImagePasteAndDropMessage {
  role: 'user' | 'assistant';
  content: string;
  timestamp?: number;
}

export interface UseImagePasteAndDropDeps<TMessage extends UseImagePasteAndDropMessage> {
  /** 当前是否正在加载（流式生成中），加载时禁用拖拽与粘贴。 */
  loading: Ref<boolean>;
  /** 主消息列表，超大图错误会以 assistant 消息形式追加到此处。 */
  messages: Ref<TMessage[]>;
  /** i18n 中错误信息前缀（如 `Error` / `错误`），用于"超过 5MB 限制"提示。 */
  errorPrefix: ComputedRef<string> | Ref<string>;
  /** 收到非图片文件时的处理函数（通常是上传到 /file/summarize 或 /file/translate）。 */
  processFileUpload: (file: File) => Promise<void> | void;
  /** 单张图片字节上限，默认 5 MiB；超过会被拒绝并提示。 */
  maxImageBytes?: number;
  /** 超过该文件大小时尝试压缩，默认 4 MiB。 */
  downscaleThresholdBytes?: number;
  /** 压缩大图时的最长边像素值，默认 2048。 */
  downscaleMaxDim?: number;
  /** 可等待发送的最大图片数量，默认 8。 */
  maxPendingImages?: number;
  /** 用于生成缩略图时的最长边像素值，默认 80。 */
  thumbnailMaxDim?: number;
}

export function computeContainSize(width: number, height: number, maxDim: number) {
  const longEdge = Math.max(width, height);
  if (longEdge <= maxDim) return { width, height };
  const scale = maxDim / longEdge;
  return {
    width: Math.max(1, Math.round(width * scale)),
    height: Math.max(1, Math.round(height * scale)),
  };
}

export function shouldDownscaleImage(
  fileSize: number,
  width: number,
  height: number,
  thresholdBytes: number,
  maxDim: number,
) {
  return fileSize > thresholdBytes && Math.max(width, height) > maxDim;
}

interface PendingImage {
  order: number;
  dataUrl: string;
  thumb: string;
}

function readImage(file: File, signal: AbortSignal) {
  const reader = new FileReader();
  let abort: () => void;
  const result = new Promise<string | null>((resolve, reject) => {
    abort = () => {
      resolve(null);
      reader.abort?.();
    };
    signal.addEventListener('abort', abort, { once: true });
    reader.onload = () => {
      if (typeof reader.result === 'string' && reader.result) resolve(reader.result);
      else reject(new Error('Empty image'));
    };
    reader.onabort = () => resolve(null);
    reader.onerror = () => reject(new Error('Failed to read image'));
    reader.readAsDataURL(file);
  });
  return result.finally(() => signal.removeEventListener('abort', abort));
}

function loadImage(dataUrl: string, signal: AbortSignal) {
  const img = new Image();
  let abort: () => void;
  const result = new Promise<HTMLImageElement | null>((resolve, reject) => {
    abort = () => {
      resolve(null);
      img.removeAttribute?.('src');
    };
    signal.addEventListener('abort', abort, { once: true });
    img.onload = () => resolve(img);
    img.onabort = () => resolve(null);
    img.onerror = () => reject(new Error('Failed to load image'));
    img.src = dataUrl;
  });
  return result.finally(() => signal.removeEventListener('abort', abort));
}

/** Read, resize and preview attachments locally. A send must wait for the whole batch. */
// eslint-disable-next-line max-lines-per-function
export function useImagePasteAndDrop<TMessage extends UseImagePasteAndDropMessage>(
  deps: UseImagePasteAndDropDeps<TMessage>,
) {
  const dragActive = ref(false);
  let dragCounter = 0;

  const images = shallowRef<PendingImage[]>([]);
  const pendingImageDataList = computed(() => images.value.map((image) => image.dataUrl));
  const pendingImageThumbs = computed(() => images.value.map((image) => image.thumb));
  let generation = new AbortController();
  let order = 0;
  const preparing = ref(0);
  const imagePreparing = computed(() => preparing.value > 0);

  const maxImageBytes = deps.maxImageBytes ?? 5 * 1024 * 1024;
  const downscaleThresholdBytes = deps.downscaleThresholdBytes ?? 4 * 1024 * 1024;
  const downscaleMaxDim = deps.downscaleMaxDim ?? 2048;
  const maxPendingImages = deps.maxPendingImages ?? 8;
  const thumbnailMaxDim = deps.thumbnailMaxDim ?? 80;

  function onBodyDragOver(e: DragEvent) {
    if (deps.loading.value) return;
    if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy';
  }

  function onBodyDragEnter(_e: DragEvent) {
    if (deps.loading.value) return;
    dragCounter++;
    dragActive.value = true;
  }

  function onBodyDragLeave(_e: DragEvent) {
    dragCounter--;
    if (dragCounter <= 0) {
      dragCounter = 0;
      dragActive.value = false;
    }
  }

  function onBodyDrop(e: DragEvent) {
    dragCounter = 0;
    dragActive.value = false;
    if (deps.loading.value) return;
    const files = Array.from(e.dataTransfer?.files ?? []);
    if (!files.length) return;
    for (const file of files) {
      if (file.type.startsWith('image/')) {
        readFileAsDataUrl(file);
      } else {
        void deps.processFileUpload(file);
      }
    }
  }

  function onPasteImage(e: ClipboardEvent) {
    const items = e.clipboardData?.items;
    if (!items || deps.loading.value) return;
    const files: File[] = [];
    for (const item of items) {
      if (!item.type.startsWith('image/')) continue;
      const file = item.getAsFile();
      if (file) files.push(file);
    }
    if (!files.length) return;
    e.preventDefault();
    for (const file of files) readFileAsDataUrl(file);
  }

  function readFileAsDataUrl(file: File) {
    if (!deps.loading.value) void prepareImage(file, file.size);
  }

  function setPendingImageDataUrl(dataUrl: string, sourceSize = estimateDataUrlBytes(dataUrl)) {
    return prepareImage(dataUrl, sourceSize);
  }

  async function replacePendingImageDataUrl(
    index: number,
    dataUrl: string,
    sourceSize = estimateDataUrlBytes(dataUrl),
  ) {
    const target = images.value[index];
    if (target) await prepareImage(dataUrl, sourceSize, target);
  }

  async function prepareImage(source: File | string, sourceSize: number, target?: PendingImage) {
    const { signal } = generation;
    const position = target?.order ?? ++order;
    preparing.value++;
    try {
      const dataUrl = typeof source === 'string' ? source : await readImage(source, signal);
      if (!dataUrl || signal.aborted) return;
      const img = await loadImage(dataUrl, signal);
      if (!img || signal.aborted) return;
      const prepared = preparePendingImage(img, dataUrl, sourceSize);
      if (!prepared || signal.aborted) return;
      const image = { ...prepared, order: position };
      // Keep source order even when a smaller image loads first. An edit follows
      // its original image if an earlier attachment is removed while decoding.
      images.value = target
        ? images.value.map((item) => (item === target ? image : item))
        : [...images.value, image].sort((a, b) => a.order - b.order).slice(-maxPendingImages);
    } catch {
      if (signal.aborted) return;
      deps.messages.value.push({
        role: 'assistant',
        content: `${deps.errorPrefix.value}: Failed to read image`,
        timestamp: Date.now(),
      } as TMessage);
    } finally {
      if (!signal.aborted) preparing.value--;
    }
  }

  function preparePendingImage(img: HTMLImageElement, dataUrl: string, sourceSize: number) {
    let normalizedDataUrl = dataUrl;
    if (
      shouldDownscaleImage(
        sourceSize,
        img.width,
        img.height,
        downscaleThresholdBytes,
        downscaleMaxDim,
      )
    ) {
      const size = computeContainSize(img.width, img.height, downscaleMaxDim);
      normalizedDataUrl = renderImageDataUrl(img, size.width, size.height, 'image/jpeg', 0.85);
    }
    if (estimateDataUrlBytes(normalizedDataUrl) > maxImageBytes) {
      deps.messages.value.push({
        role: 'assistant',
        content: `${deps.errorPrefix.value}: Image exceeds 5MB limit`,
        timestamp: Date.now(),
      } as TMessage);
      return null;
    }
    const thumbSize = computeContainSize(img.width, img.height, thumbnailMaxDim);
    const thumb = renderImageDataUrl(img, thumbSize.width, thumbSize.height, 'image/png', 0.7);
    return { dataUrl: normalizedDataUrl, thumb };
  }

  function renderImageDataUrl(
    img: CanvasImageSource,
    width: number,
    height: number,
    type: string,
    quality: number,
  ) {
    const canvas = document.createElement('canvas');
    canvas.width = width;
    canvas.height = height;
    canvas.getContext('2d')!.drawImage(img, 0, 0, width, height);
    return canvas.toDataURL(type, quality);
  }

  function estimateDataUrlBytes(dataUrl: string) {
    const comma = dataUrl.indexOf(',');
    const payload = comma >= 0 ? dataUrl.slice(comma + 1) : dataUrl;
    return Math.ceil((payload.length * 3) / 4);
  }

  function clearPendingImage() {
    const old = generation;
    generation = new AbortController();
    images.value = [];
    preparing.value = 0;
    old.abort();
  }
  if (getCurrentScope()) onScopeDispose(clearPendingImage);

  function removePendingImage(index: number) {
    if (index < 0 || index >= images.value.length) return;
    images.value = images.value.filter((_, i) => i !== index);
  }

  return {
    dragActive,
    imagePreparing,
    pendingImageDataList,
    pendingImageThumbs,
    onBodyDragOver,
    onBodyDragEnter,
    onBodyDragLeave,
    onBodyDrop,
    onPasteImage,
    readFileAsDataUrl,
    setPendingImageDataUrl,
    replacePendingImageDataUrl,
    clearPendingImage,
    removePendingImage,
  };
}
