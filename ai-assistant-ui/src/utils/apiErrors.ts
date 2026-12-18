export const API_REDIRECT_BLOCKED = 'API_REDIRECT_BLOCKED';

export async function readJsonError(
  response: Response,
): Promise<Record<string, unknown> | undefined> {
  if (typeof response.json !== 'function') return undefined;
  try {
    const value: unknown = await response.json();
    return value != null && typeof value === 'object'
      ? (value as Record<string, unknown>)
      : undefined;
  } catch {
    return undefined;
  }
}

export class AiAssistantApiError extends Error {
  constructor(
    message: string,
    public readonly status: number,
    public readonly errorCode?: string,
    public readonly requestId?: string,
  ) {
    super(message);
    this.name = 'AiAssistantApiError';
  }
}

export function throwForStreamErrorFrame(data: string, requestId?: string): void {
  const match = data.match(/^\[([A-Z_]+)]\s*(.*)$/s);
  if (!match) return;
  const [, code, message] = match;
  if (
    code?.endsWith('ERROR') ||
    code === 'RATE_LIMITED' ||
    code === 'TIMEOUT' ||
    code === 'QUOTA_EXCEEDED'
  ) {
    throw new AiAssistantApiError(message || code, 200, code, requestId);
  }
}
