import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  submitKnowledgeIngestion,
  getKnowledgeIngestion,
  cancelKnowledgeIngestion,
  AiAssistantApiError,
} from './api';

afterEach(() => vi.unstubAllGlobals());

const metadata = {
  collection: 'policies',
  sourceName: 'policy.txt',
  replaceId: null,
  createdAt: '2026-01-01T00:00:00Z',
  updatedAt: '2026-01-01T00:00:00Z',
  failureCode: null,
};

describe('private knowledge ingestion lifecycle client', () => {
  it('keeps 202 queued distinct from document readiness and carries session credentials', async () => {
    const fetcher = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          ...metadata,
          id: 'job-1',
          state: 'queued',
          document: null,
        }),
        { status: 202 },
      ),
    );
    vi.stubGlobal('fetch', fetcher);
    const result = await submitKnowledgeIngestion(
      '/ai-assistant',
      new File(['body'], 'policy.txt'),
      {
        token: 'test-service-token',
        collection: 'policies',
        idempotencyKey: 'upload-1',
      },
    );
    expect(result.state).toBe('queued');
    expect(result.document).toBeNull();
    const [, request] = fetcher.mock.calls[0];
    expect(request.credentials).toBe('same-origin');
    expect(request.headers).toEqual({
      'X-AI-Token': 'test-service-token',
      'Idempotency-Key': 'upload-1',
    });
    expect(request.body.get('collection')).toBe('policies');
    expect(request.body.has('userId')).toBe(false);
    expect(request.body.has('tenantId')).toBe(false);
  });

  it('preserves queue saturation and idempotency conflicts as HTTP failures', async () => {
    const fetcher = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ detail: 'queue full' }), { status: 429 }),
      )
      .mockResolvedValueOnce(new Response(JSON.stringify({ detail: 'conflict' }), { status: 409 }));
    vi.stubGlobal('fetch', fetcher);
    const file = new File(['content'], 'policy.txt');
    await expect(submitKnowledgeIngestion('/assistant', file)).rejects.toMatchObject({
      status: 429,
    });
    await expect(submitKnowledgeIngestion('/assistant', file)).rejects.toBeInstanceOf(
      AiAssistantApiError,
    );
  });

  it('polls and cancels using owner-authenticated requests and preserves terminal state', async () => {
    const cancelled = { ...metadata, id: 'job-1', state: 'cancelled', document: null };
    const fetcher = vi
      .fn()
      .mockImplementation(() => Promise.resolve(new Response(JSON.stringify(cancelled))));
    vi.stubGlobal('fetch', fetcher);
    expect((await getKnowledgeIngestion('/assistant', 'job-1')).state).toBe('cancelled');
    expect((await cancelKnowledgeIngestion('/assistant', 'job-1')).state).toBe('cancelled');
    expect(fetcher.mock.calls.map(([, request]) => request.method)).toEqual(['GET', 'DELETE']);
    expect(fetcher.mock.calls.every(([, request]) => request.credentials === 'same-origin')).toBe(
      true,
    );
  });

  it('rejects malformed idempotency keys before uploading', async () => {
    const fetcher = vi.fn();
    vi.stubGlobal('fetch', fetcher);
    await expect(
      submitKnowledgeIngestion('/assistant', new File(['body'], 'file.txt'), {
        idempotencyKey: 'invalid\r\nheader',
      }),
    ).rejects.toThrow('Invalid ingestion idempotency key');
    expect(fetcher).not.toHaveBeenCalled();
  });
});
