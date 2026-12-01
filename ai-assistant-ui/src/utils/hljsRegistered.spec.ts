import { describe, expect, it, vi } from 'vitest';

import hljs, { ensureLanguage } from './hljsRegistered';

describe('hljsRegistered (core)', () => {
  it('eagerly registers the core code block languages', () => {
    ['javascript', 'typescript', 'json', 'python', 'bash', 'shell', 'xml'].forEach((language) => {
      expect(hljs.getLanguage(language), language).toBeTruthy();
    });
  });

  it('eagerly registers the core aliases used in fenced Markdown blocks', () => {
    ['js', 'ts', 'tsx', 'py', 'sh', 'zsh', 'html', 'xhtml'].forEach((alias) => {
      expect(hljs.getLanguage(alias), alias).toBeTruthy();
    });
  });

  it('does not register unrelated languages', () => {
    expect(hljs.getLanguage('brainfuck')).toBeUndefined();
  });

  it('can highlight registered aliases without throwing', () => {
    const result = hljs.highlight('const value: string = "ok";', { language: 'ts' });

    expect(result.language).toBe('ts');
    expect(result.value).toContain('value');
  });
});

describe('hljsRegistered (extended, lazy-loaded)', () => {
  it('does not register extended languages eagerly', () => {
    expect(hljs.getLanguage('rust')).toBeUndefined();
    expect(hljs.getLanguage('csharp')).toBeUndefined();
    expect(hljs.getLanguage('kotlin')).toBeUndefined();
    expect(hljs.getLanguage('sql')).toBeUndefined();
  });

  it('returns false synchronously for an unknown alias', () => {
    expect(ensureLanguage('totally-unknown-lang')).toBe(false);
  });

  it.each([
    ['java', 'java'],
    ['go', 'go'],
    ['rs', 'rust'],
    ['c', 'c'],
    ['cpp', 'cpp'],
    ['cs', 'csharp'],
    ['kt', 'kotlin'],
    ['swift', 'swift'],
    ['rb', 'ruby'],
    ['php', 'php'],
    ['yml', 'yaml'],
    ['scss', 'css'],
    ['md', 'markdown'],
    ['sql', 'sql'],
  ])('loads %s and registers its canonical name %s', async (alias, canonical) => {
    ensureLanguage(alias);
    ensureLanguage(canonical);
    await vi.waitFor(() => expect(hljs.getLanguage(alias)).toBeTruthy());
    expect(ensureLanguage(canonical)).toBe(true);
  });
});
