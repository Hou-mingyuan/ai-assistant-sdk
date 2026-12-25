import { describe, expect, it, vi } from 'vitest';

import {
  computeContainSize,
  shouldDownscaleImage,
  useImagePasteAndDrop,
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

describe('replacePendingImageDataUrl', () => {
  it('discards late file reads and pending image decoding when attachments are cleared', async () => {
    const api = useImagePasteAndDrop({
      loading: { value: false },
      messages: { value: [] },
      errorPrefix: { value: 'error' },
      processFileUpload: () => undefined,
    });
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
    const api = useImagePasteAndDrop({
      loading: { value: false },
      messages: { value: [] },
      errorPrefix: { value: 'Error' },
      processFileUpload: () => undefined,
    });

    expect(typeof api.replacePendingImageDataUrl).toBe('function');
  });
});
