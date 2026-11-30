import type { ProviderProtocol } from './useConnectionConfig';

export const PROTOCOL_OPTIONS: ReadonlyArray<{
  id: ProviderProtocol;
  labelZh: string;
  labelEn: string;
}> = [
  { id: 'openai', labelZh: 'OpenAI 兼容', labelEn: 'OpenAI' },
  { id: 'openai-responses', labelZh: 'OpenAI Responses', labelEn: 'OpenAI Responses' },
  { id: 'anthropic', labelZh: 'Anthropic', labelEn: 'Anthropic' },
  { id: 'gemini', labelZh: 'Gemini', labelEn: 'Gemini' },
];

export function protocolShortLabel(proto: ProviderProtocol): string {
  if (proto === 'anthropic') return 'ANT';
  if (proto === 'gemini') return 'GEM';
  if (proto === 'openai-responses') return 'RESP';
  return 'OAI';
}

export function protocolBaseUrlPlaceholder(proto: ProviderProtocol): string {
  if (proto === 'anthropic') return 'https://api.anthropic.com';
  if (proto === 'gemini') return 'https://generativelanguage.googleapis.com';
  return 'https://api.openai.com/v1';
}

export function protocolModelPlaceholder(proto: ProviderProtocol): string {
  if (proto === 'anthropic') return 'claude-sonnet-4-20250514';
  if (proto === 'gemini') return 'gemini-2.5-flash';
  return '手动输入模型 ID 后按回车添加，如 deepseek-chat';
}

export function protocolBaseUrlHint(proto: ProviderProtocol, isZh: boolean): string {
  if (!isZh) {
    if (proto === 'anthropic') return 'Root or /v1 base URL';
    if (proto === 'gemini') return 'Root or /v1beta base URL';
    if (proto === 'openai-responses') return 'Up to /v1 only (no /responses)';
    return 'Up to /v1 only (no /chat/completions)';
  }
  if (proto === 'anthropic') return '写到根路径或 /v1 即可';
  if (proto === 'gemini') return '写到根路径或 /v1beta 即可';
  if (proto === 'openai-responses') return '写到 /v1 即可，无需 /responses';
  return '写到 /v1 即可，无需 /chat/completions';
}
