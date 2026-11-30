import type { ProviderProtocol } from '../composables/useConnectionConfig';

export type ReasoningEffort = 'low' | 'medium' | 'high' | 'xhigh' | 'max';
export type EffortChoice = Exclude<ReasoningEffort, 'xhigh'> | 'default';

export function requestEffort(
  protocol: ProviderProtocol,
  model: string,
  choice?: EffortChoice,
): ReasoningEffort | undefined {
  if (choice === 'default') return 'medium';
  // Chat Completions for this model advertises xhigh as its maximum.
  if (
    choice === 'max' &&
    protocol === 'openai' &&
    /^gpt-6-luna(?:-\d{4}-\d{2}-\d{2})?$/.test(model)
  )
    return 'xhigh';
  return choice;
}

export function effortStops(model: string): readonly EffortChoice[] {
  const id = model.replace(/-\d{4}-\d{2}-\d{2}$/, '');
  const hasMax = /^gpt-6(?:\.[12])?-(?:astra|sol|terra|luna)$/.test(id);
  return hasMax ? ['default', 'low', 'high', 'max'] : ['default', 'low', 'medium', 'high'];
}

export function supportsReasoningEffort(protocol: ProviderProtocol, model: string): boolean {
  if (protocol !== 'openai' && protocol !== 'openai-responses') return false;
  const id = model.replace(/-\d{4}-\d{2}-\d{2}$/, '');
  return /^(?:o1|o3(?:-mini)?|o4-mini|gpt-5(?:\.[1-6])?(?:-mini|-nano)?|gpt-6(?:\.[12])?-(?:sol|terra|astra|luna))$/.test(
    id,
  );
}
