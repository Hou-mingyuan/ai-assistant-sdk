import { flushPromises } from '@vue/test-utils';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { effectScope, ref } from 'vue';

import {
  computeContainSize,
  shouldDownscaleImage,
  useImagePasteAndDrop,
  type UseImagePasteAndDropMessage,
} from './useImagePasteAndDrop';

describe('computeContainSize', () => {
  it('keeps images within the target long edge while preserving aspect ratio', () => {
    expect(computeContainSize(4096, 2048, 2048)).toEqual({ width: 2048, height: 1024 });
    expect(computeContainSize(1200, 2400, 1200)).toEqual({ width: 600, height: 1200 });
  });

  it('does not upscale small images', () => {
    expect(computeContainSize(800, 600, 2048)).toEqual({ width: 800, height: 600 });
  });
});

describe('shouldDownscaleImage', () => {
  it('downscales only large files whose dimensions exceed the target long edge', () => {
    expect(shouldDownscaleImage(4 * 1024 * 1024 + 1, 4096, 2160, 4 * 1024 * 1024, 2048)).toBe(true);
    expect(shouldDownscaleImage(4 * 1024 * 1024 - 1, 4096, 2160, 4 * 1024 * 1024, 2048)).toBe(
      false,
    );
    expect(shouldDownscaleImage(6 * 1024 * 1024, 1600, 1200, 4 * 1024 * 1024, 2048)).toBe(false);
  });
});

function createApi(maxImageBytes?: number) {
  const loading = ref(false);
  const messages = ref<UseImagePasteAndDropMessage[]>([]);
  const processFileUpload = vi.fn();
  const api = useImagePasteAndDrop({
    loading,
    messages,
    errorPrefix: ref('Error'),
    processFileUpload,
    maxImageBytes,
  });
  return { api, loading, messages, processFileUpload };
}

const first = 'data:image/png;base64,AAAA';
const second = 'data:image/png;base64,BBBB';
const png = () => new File(['fake'], 'private-name.png', { type: 'image/png' });

function mockPreparation() {
  class Reader {
    onload!: () => void;
    onerror!: () => void;
    onabort!: () => void;
    abort = vi.fn();
    result: string | null = first;
    readAsDataURL() {
      reads.push(this);
    }
  }
  class Decoder {
    onload!: () => void;
    onerror!: () => void;
    onabort!: () => void;
    removeAttribute = vi.fn();
    width = 80;
    height = 64;
    src = '';
    constructor() {
      decodes.push(this);
    }
  }
  const reads: Reader[] = [];
  const decodes: Decoder[] = [];
  vi.stubGlobal('FileReader', Reader);
  vi.stubGlobal('Image', Decoder);
  let source = '';
  const drawImage = (image: Decoder) => {
    source = image.src;
  };
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue({
    drawImage,
  } as unknown as CanvasRenderingContext2D);
  const render = vi
    .spyOn(HTMLCanvasElement.prototype, 'toDataURL')
    .mockImplementation(() => 'thumb:' + source);
  return { reads, decodes, render, Reader };
}

function clipboard(files: File[]) {
  const items = files.map((file) => ({ type: file.type, getAsFile: () => file }));
  return { clipboardData: { items }, preventDefault: vi.fn() } as unknown as ClipboardEvent;
}

describe('image preparation', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('waits for every pasted image and pairs thumbnails in selection order', async () => {
    const { api } = createApi();
    const { reads, decodes } = mockPreparation();
    const event = clipboard([png(), png()]);
    expect(api.imagePreparing.value).toBe(false);
    api.onPasteImage(event);
    expect(event.preventDefault).toHaveBeenCalledTimes(1);
    expect(api.imagePreparing.value).toBe(true);
    expect(reads).toHaveLength(2);
    reads[1].result = second;
    reads[1].onload();
    await flushPromises();
    decodes[0].onload();
    await flushPromises();
    expect(api.pendingImageDataList.value).toEqual([second]);
    expect(api.imagePreparing.value).toBe(true);
    reads[0].onload();
    await flushPromises();
    expect(api.imagePreparing.value).toBe(true);
    decodes[1].onload();
    await flushPromises();
    expect(api.imagePreparing.value).toBe(false);
    expect(api.pendingImageDataList.value).toEqual([first, second]);
    expect(api.pendingImageThumbs.value).toEqual(['thumb:' + first, 'thumb:' + second]);
  });

  it('keeps plain paste and non-image drops intact, and ignores images while streaming', async () => {
    const { api, loading, processFileUpload } = createApi();
    const { reads, decodes } = mockPreparation();
    const text = new File(['text'], 'a.txt', { type: 'text/plain' });
    const paste = clipboard([text]);
    api.onPasteImage(paste);
    expect(paste.preventDefault).not.toHaveBeenCalled();
    const drop = { dataTransfer: { files: [png(), text] } } as unknown as DragEvent;
    loading.value = true;
    api.onBodyDrop(drop);
    api.onPasteImage(clipboard([png()]));
    api.readFileAsDataUrl(png());
    expect(reads).toHaveLength(0);
    expect(api.imagePreparing.value).toBe(false);
    loading.value = false;
    api.onBodyDrop(drop);
    expect(processFileUpload).toHaveBeenCalledExactlyOnceWith(text);
    expect(api.imagePreparing.value).toBe(true);
    reads[0].onload();
    await flushPromises();
    decodes[0].onload();
    await flushPromises();
    expect(api.imagePreparing.value).toBe(false);
    expect(api.pendingImageDataList.value).toEqual([first]);
  });

  it.each(['error', 'empty', 'throw', 'abort'])(
    'releases a failed file read (%s)',
    async (failure) => {
      const { api, messages } = createApi();
      const { reads, decodes, Reader } = mockPreparation();
      if (failure === 'throw') {
        vi.spyOn(Reader.prototype, 'readAsDataURL').mockImplementationOnce(() => {
          throw new Error('private-name.png');
        });
      }
      api.readFileAsDataUrl(png());
      expect(api.imagePreparing.value).toBe(true);
      if (failure === 'error') reads[0].onerror();
      if (failure === 'abort') reads[0].onabort();
      if (failure === 'empty') {
        reads[0].result = null;
        reads[0].onload();
      }
      await flushPromises();
      expect(api.imagePreparing.value).toBe(false);
      expect(decodes).toHaveLength(0);
      expect(messages.value.map((message) => message.content)).toEqual(
        failure === 'abort' ? [] : ['Error: Failed to read image'],
      );
    },
  );

  it.each([
    ['decode', ['Error: Failed to read image']],
    ['canvas', ['Error: Failed to read image']],
    ['size', ['Error: Image exceeds 5MB limit']],
    ['abort', []],
  ])('keeps existing images when a preview fails (%s)', async (failure, errors) => {
    const { api, messages } = createApi(3);
    const { decodes, render } = mockPreparation();
    const ready = api.setPendingImageDataUrl(first);
    decodes[0].onload();
    await ready;
    const next = api.setPendingImageDataUrl(failure === 'size' ? second + 'BBBB' : second);
    expect(api.imagePreparing.value).toBe(true);
    if (failure === 'decode') decodes[1].onerror();
    if (failure === 'abort') decodes[1].onabort();
    if (failure === 'canvas') {
      render.mockImplementationOnce(() => {
        throw new Error('private-name.png');
      });
      decodes[1].onload();
    }
    if (failure === 'size') decodes[1].onload();
    await next;
    expect(api.imagePreparing.value).toBe(false);
    expect(api.pendingImageDataList.value).toEqual([first]);
    expect(api.pendingImageThumbs.value).toEqual(['thumb:' + first]);
    expect(messages.value.map((message) => message.content)).toEqual(errors);
  });

  it('cancels stale reads and decodes without unlocking the new batch', async () => {
    const { api, messages } = createApi();
    const { reads, decodes } = mockPreparation();
    api.readFileAsDataUrl(png());
    const old = api.setPendingImageDataUrl(first);
    api.clearPendingImage();
    expect(api.imagePreparing.value).toBe(false);
    expect(reads[0].abort).toHaveBeenCalledOnce();
    expect(decodes[0].removeAttribute).toHaveBeenCalledWith('src');
    const fresh = api.setPendingImageDataUrl(second);
    reads[0].onload();
    decodes[0].onerror();
    await old;
    await flushPromises();
    expect(api.imagePreparing.value).toBe(true);
    expect(api.pendingImageDataList.value).toEqual([]);
    expect(messages.value).toEqual([]);
    expect(decodes).toHaveLength(2);
    decodes[1].onload();
    await fresh;
    expect(api.imagePreparing.value).toBe(false);
    expect(api.pendingImageDataList.value).toEqual([second]);
  });

  it('discards pending file reads on scope disposal', async () => {
    const scope = effectScope();
    const { api } = scope.run(createApi)!;
    const { reads, decodes } = mockPreparation();
    api.readFileAsDataUrl(png());
    scope.stop();
    reads[0].onload();
    await flushPromises();
    expect(reads[0].abort).toHaveBeenCalledOnce();
    expect(decodes).toHaveLength(0);
    expect(api.imagePreparing.value).toBe(false);
  });

  it('does not overwrite the next image when the edited one is removed', async () => {
    const { api } = createApi();
    const { decodes } = mockPreparation();
    const added = Promise.all([
      api.setPendingImageDataUrl(first),
      api.setPendingImageDataUrl(second),
    ]);
    decodes[0].onload();
    decodes[1].onload();
    await added;
    const edited = api.replacePendingImageDataUrl(0, 'data:image/png;base64,CCCC');
    expect(api.imagePreparing.value).toBe(true);
    api.removePendingImage(0);
    decodes[2].onload();
    await edited;
    expect(api.imagePreparing.value).toBe(false);
    expect(api.pendingImageDataList.value).toEqual([second]);
    expect(api.pendingImageThumbs.value).toEqual(['thumb:' + second]);
  });
});

describe('replacePendingImageDataUrl', () => {
  it('discards late file reads and pending image decoding when attachments are cleared', async () => {
    const { api } = createApi();
    const reads: Array<() => void> = [];
    const decodes: Array<() => void> = [];
    vi.stubGlobal(
      'FileReader',
      class {
        onload!: () => void;
        readAsDataURL() {
          reads.push(() => this.onload());
        }
      },
    );
    vi.stubGlobal(
      'Image',
      class {
        onload!: () => void;
        set src(_s: string) {
          decodes.push(() => this.onload());
        }
      },
    );
    try {
      api.readFileAsDataUrl(new File(['fake'], 'one.png'));
      const old = api.setPendingImageDataUrl('data:image/png;base64,AA==');
      expect(decodes).toHaveLength(1);
      api.clearPendingImage();
      reads[0]();
      expect(decodes).toHaveLength(1);
      decodes[0]();
      await old;
      expect(api.pendingImageDataList.value).toEqual([]);
      expect(api.pendingImageThumbs.value).toEqual([]);
    } finally {
      vi.unstubAllGlobals();
    }
  });
  it('is exposed for editing an existing pending image', () => {
    const { api } = createApi();

    expect(typeof api.replacePendingImageDataUrl).toBe('function');
  });
});
