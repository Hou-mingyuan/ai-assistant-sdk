import { API_REDIRECT_BLOCKED } from './apiErrors';

const REDIRECT_STATUSES = new Set([301, 302, 303, 307, 308]);
export const API_REDIRECT_MESSAGE = 'API redirect blocked. Use the final API base URL.';

export function blockedRedirectResult() {
  return { success: false as const, error: API_REDIRECT_MESSAGE, errorCode: API_REDIRECT_BLOCKED };
}

export async function fetchBackend(
  url: string,
  options: RequestInit & { headers: Record<string, string> },
): Promise<Response | null> {
  if (!options.headers['X-AI-Token'] && !options.headers['X-AI-Upstream-Key']) {
    return fetch(url, options);
  }
  // Manual mode stops the browser before it can follow a redirect and lets us
  // distinguish a blocked redirect from a connection failure.
  const res = await fetch(url, { ...options, redirect: 'manual' });
  if (res.type === 'opaqueredirect' || REDIRECT_STATUSES.has(res.status)) return null;
  return res;
}
