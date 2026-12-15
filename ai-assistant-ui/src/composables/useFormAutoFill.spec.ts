// @vitest-environment jsdom
import { describe, it, expect, beforeEach, vi } from 'vitest';
import { computed, ref } from 'vue';
import {
  useFormAutoFill,
  type FormAutoFillOptions,
  type TableModeOptions,
} from './useFormAutoFill';

function makeDeps(opts: FormAutoFillOptions = {}) {
  const optionsRef = ref<FormAutoFillOptions>(opts);
  return {
    deps: { options: computed(() => optionsRef.value) },
    setOptions(next: FormAutoFillOptions) {
      optionsRef.value = next;
    },
  };
}

function mountForm(html: string) {
  document.body.innerHTML = '';
  const root = document.createElement('div');
  root.innerHTML = html;
  document.body.appendChild(root);
  return root;
}

describe('useFormAutoFill - real LLM fallback orchestration', () => {
  it('requires an explicit action, previews suggestions and supports fill/undo', async () => {
    const root = mountForm('<input name="email" />');
    const { deps } = makeDeps({ allowLlmFallback: true });
    const requestLlm = vi.fn(
      async () => '[{"index":0,"fieldId":"' + f.availableFields.value[0].id + '"}]',
    );
    const f = useFormAutoFill({ ...deps, requestLlm });
    await f.triggerFromText('收件渠道: test@example.com');
    expect(requestLlm).not.toHaveBeenCalled();
    await f.matchWithLlm();
    expect(requestLlm).toHaveBeenCalledOnce();
    expect(requestLlm.mock.calls[0]).toBeDefined();
    expect((root.querySelector('input') as HTMLInputElement).value).toBe('');
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 0 });
    expect((root.querySelector('input') as HTMLInputElement).value).toBe('test@example.com');
    f.undoLastFill();
    expect((root.querySelector('input') as HTMLInputElement).value).toBe('');
    f.dismissToast();
  });
  it('ignores a response after the dialog closes or is replaced', async () => {
    mountForm('<input name="email" />');
    const { deps } = makeDeps({ allowLlmFallback: true });
    let resolveRequest!: (text: string) => void;
    let signal: AbortSignal | undefined;
    const f = useFormAutoFill({
      ...deps,
      requestLlm: (_prompt, requestSignal) => {
        signal = requestSignal;
        return new Promise((resolve) => {
          resolveRequest = resolve;
        });
      },
    });
    await f.triggerFromText('收件渠道: test@example.com');
    const pending = f.matchWithLlm();
    f.closeDialog();
    await f.triggerFromText('姓名: Alice');
    resolveRequest('[]');
    await pending;
    expect(signal?.aborted).toBe(true);
    expect(f.matches.value[0].pair.key).toBe('姓名');
    expect(f.llmError.value).toBe('');
    expect(f.llmLoading.value).toBe(false);
  });
  it('keeps local/manual matches and values when the provider fails', async () => {
    mountForm('<input name="email" />');
    const { deps } = makeDeps({ allowLlmFallback: true });
    const f = useFormAutoFill({
      ...deps,
      requestLlm: async () => {
        throw new Error('network unavailable');
      },
    });
    await f.triggerFromText('收件渠道: test@example.com');
    await f.matchWithLlm();
    expect(f.llmError.value).toBe('network unavailable');
    expect(f.matches.value[0].pair.value).toBe('test@example.com');
    f.overrideMatch(0, f.availableFields.value[0].id);
    expect(f.matches.value[0].field).not.toBeNull();
    f.closeDialog();
  });
});

describe('useFormAutoFill - inspectPasteText (auto detect)', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('opens dialog when paste contains ≥ autoDetectMinPairs', () => {
    mountForm(`
      <input name="name" />
      <input name="age" />
      <input name="email" />
    `);
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    const opened = f.inspectPasteText('name: Alice\nage: 30\nemail: a@x.com');
    expect(opened).toBe(true);
    expect(f.dialogOpen.value).toBe(true);
    expect(f.matches.value).toHaveLength(3);
  });

  it('skips when fewer than minPairs', () => {
    const { deps } = makeDeps({ autoDetectMinPairs: 3 });
    const f = useFormAutoFill(deps);
    expect(f.inspectPasteText('name: Alice\nage: 30')).toBe(false);
    expect(f.dialogOpen.value).toBe(false);
  });

  it('is disabled when autoDetectPaste=false', () => {
    const { deps } = makeDeps({ autoDetectPaste: false });
    const f = useFormAutoFill(deps);
    expect(f.inspectPasteText('a: 1\nb: 2\nc: 3')).toBe(false);
  });

  it('returns false on empty/non-pair input', () => {
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    expect(f.inspectPasteText('')).toBe(false);
    expect(f.inspectPasteText('just some prose')).toBe(false);
  });
});

describe('useFormAutoFill - triggerFromText (slash command)', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('opens dialog even when only 1 pair (no minPairs gate)', async () => {
    mountForm(`<input name="name" />`);
    const { deps } = makeDeps({ autoDetectMinPairs: 5 });
    const f = useFormAutoFill(deps);
    const ok = await f.triggerFromText('name: Alice');
    expect(ok).toBe(true);
    expect(f.dialogOpen.value).toBe(true);
  });

  it('returns false and records failure reason when input is empty or has no pairs', async () => {
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    expect(await f.triggerFromText('')).toBe(false);
    expect(f.lastTriggerFailure.value).toBe('empty');

    const ok = await f.triggerFromText('this is not key-value');
    expect(ok).toBe(false);
    expect(f.lastTriggerFailure.value).toBe('no-pairs');
    expect(f.dialogOpen.value).toBe(false);
  });
});

describe('useFormAutoFill - default selection (decision 4-C)', () => {
  it('does not preselect password inputs even when the field name is an exact match', async () => {
    const root = mountForm('<input name="password" type="password"><input name="city">');
    const fill = useFormAutoFill(makeDeps().deps);
    await fill.triggerFromText('password: synthetic-new-fixture\ncity: 上海');
    expect([...fill.selectedIndices.value]).toEqual([1]);
    fill.setAllSelections(true);
    expect([...fill.selectedIndices.value]).toEqual([1]);
    expect(fill.confirmFill()).toEqual({ filled: 1, failed: 0 });
    expect(root.querySelector<HTMLInputElement>('[name=password]')!.value).toBe('');
  });
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('pre-selects empty fields above defaultPickConfidence', () => {
    mountForm(`
      <input name="name" />
      <input name="age" value="20" />
    `);
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    f.inspectPasteText('name: Alice\nage: 30');
    expect(f.selectedIndices.value.has(0)).toBe(true);
    expect(f.selectedIndices.value.has(1)).toBe(false);
  });

  it('does not pre-select when confidence below defaultPickConfidence', () => {
    mountForm(`<input name="totallyDifferentName" />`);
    const { deps } = makeDeps({ defaultPickConfidence: 90 });
    const f = useFormAutoFill(deps);
    f.inspectPasteText('totalldfferentName: foo\nb: 2');
    expect(f.selectedIndices.value.size).toBeLessThanOrEqual(1);
  });
});

describe('useFormAutoFill - confirmFill + undo', () => {
  it('checks that the configured selector still resolves to the original form during host events', async () => {
    const root = mountForm('<form class="active"><input name="first"><input name="second"></form>');
    const f = useFormAutoFill(makeDeps({ target: '.active' }).deps);
    const [first, second] = root.querySelectorAll('input');
    await f.triggerFromText('first: Alice\nsecond: Later');
    first.addEventListener('input', () =>
      root.prepend(root.querySelector('form')!.cloneNode(true)),
    );
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 1 });
    expect(second.value).toBe('');
  });
  it('edits only the preview, requires reselection, and preserves later manual changes on undo', async () => {
    const root = mountForm(
      '<input name="stay" type="date" value="2025-02-18"><input name="count" type="number" value="4">',
    );
    const f = useFormAutoFill(makeDeps().deps);
    const values = () => [...root.querySelectorAll('input')].map((el) => el.value);
    await f.triggerFromText('stay: 2025-02-30\ncount: 2人3晚');
    f.editValue(0, '2025年2月28日');
    f.editValue(1, '2人');
    expect(f.selectedIndices.value.size).toBe(0);
    f.setAllSelections(true);
    f.editValue(1, '3人');
    expect([...f.selectedIndices.value]).toEqual([0]);
    expect(values()).toEqual(['2025-02-18', '4']);
    f.toggleSelection(1);
    expect(f.confirmFill()).toEqual({ filled: 2, failed: 0 });
    expect(values()).toEqual(['2025-02-28', '3']);
    root.querySelector<HTMLInputElement>('[name=count]')!.value = '5';
    f.undoLastFill();
    expect(values()).toEqual(['2025-02-18', '5']);
  });
  it('rechecks label and bounds before each write even when the proposed value remains valid', async () => {
    const root = mountForm(
      '<input name="first"><label>原金额<input name="amount" type="number" max="2000"></label><input name="total" type="number" max="2000">',
    );
    const [first, amount, total] = root.querySelectorAll('input');
    const f = useFormAutoFill(makeDeps().deps);
    await f.triggerFromText('first: A\namount: 400\ntotal: 450');
    expect(f.selectedIndices.value.size).toBe(3);
    first.addEventListener('change', () => {
      amount.parentElement!.firstChild!.textContent = '罚金';
      total.max = '1000';
    });
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 2 });
    expect([amount.value, total.value]).toEqual(['', '']);
  });
  it('keeps the old form untouched after replacement and clears typed corrections on cancellation', async () => {
    const root = mountForm(
      '<form id="row"><input type="date" name="stay" value="2024-01-02"></form>',
    );
    const f = useFormAutoFill(makeDeps({ target: '#row' }).deps);
    const old = root.querySelector('input')!;
    await f.triggerFromText('stay: 2025-02-30');
    f.editValue(0, '2025-02-28');
    f.toggleSelection(0);
    f.closeDialog();
    expect(f.confirmFill().filled).toBe(0);
    await f.triggerFromText('stay: 2025-02-30');
    expect(f.matches.value[0].pair.value).toBe('2025-02-30');
    f.editValue(0, '2025-02-28');
    f.toggleSelection(0);
    const form = root.querySelector('form')!;
    form.replaceWith(form.cloneNode(true));
    expect(f.confirmFill()).toEqual({ filled: 0, failed: 1 });
    expect(old.value).toBe('2024-01-02');
    expect(root.querySelector('input')!.value).toBe('2024-01-02');
  });
  it('skips invalid dates and combined quantities even on select all', async () => {
    const root = mountForm(
      '<input name="stay" type="date" value="2025-07-01"><input name="people" type="number"><input name="city">',
    );
    const f = useFormAutoFill(makeDeps().deps);
    await f.triggerFromText('stay: 2025-02-30\npeople: 2人3晚\ncity: 上海');
    expect([...f.selectedIndices.value]).toEqual([2]);
    f.setAllSelections(true);
    f.toggleSelection(0);
    expect([...f.selectedIndices.value]).toEqual([2]);
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 0 });
    expect([...root.querySelectorAll('input')].map((el) => el.value)).toEqual([
      '2025-07-01',
      '',
      '上海',
    ]);
  });
  it('does not fill a later field whose meaning and bounds changed during an earlier change event', async () => {
    const root = mountForm(
      '<input name="city"><input name="amount" aria-label="报销金额" type="number" min="0" max="2000">',
    );
    const [city, amount] = root.querySelectorAll('input');
    const f = useFormAutoFill(makeDeps().deps);
    await f.triggerFromText('city: 上海\namount: 680');
    city.addEventListener('input', () => {
      amount.setAttribute('aria-label', '滞纳金');
      amount.max = '200';
    });
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 1 });
    expect(amount.value).toBe('');
  });
  it('does not carry an existing selection into a populated remapped field', async () => {
    const root = mountForm('<input name="name"><input name="city" value="原城市">');
    const f = useFormAutoFill(makeDeps().deps);
    await f.triggerFromText('name: 上海');
    expect(f.selectedIndices.value.has(0)).toBe(true);
    f.overrideMatch(0, f.availableFields.value[1].id);
    expect(f.selectedIndices.value.has(0)).toBe(false);
    f.confirmFill();
    expect(root.querySelector<HTMLInputElement>('[name=city]')!.value).toBe('原城市');
  });
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('fills selected fields and records FillRecord for undo', () => {
    mountForm(`
      <input name="name" />
      <input name="age" />
    `);
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    f.inspectPasteText('name: Alice\nage: 30');
    expect(f.selectedIndices.value.size).toBe(2);
    const r = f.confirmFill();
    expect(r.filled).toBe(2);
    expect(r.failed).toBe(0);
    expect(document.querySelector<HTMLInputElement>('input[name=name]')!.value).toBe('Alice');
    expect(document.querySelector<HTMLInputElement>('input[name=age]')!.value).toBe('30');
    expect(f.lastFillRecords.value).toHaveLength(2);
    expect(f.toastVisible.value).toBe(true);
  });

  it('keeps undo available beyond five seconds and dismisses after fifteen seconds', () => {
    vi.useFakeTimers();
    try {
      mountForm(`<input name="name" />`);
      const { deps } = makeDeps();
      const f = useFormAutoFill(deps);
      f.inspectPasteText('name: Alice\nx: y');
      f.confirmFill();

      vi.advanceTimersByTime(5_001);
      expect(f.toastVisible.value).toBe(true);
      expect(f.lastFillRecords.value).toHaveLength(1);

      vi.advanceTimersByTime(9_999);
      expect(f.toastVisible.value).toBe(false);
    } finally {
      vi.useRealTimers();
    }
  });

  it('undoLastFill restores original values', () => {
    mountForm(`
      <input name="name" value="Original" />
    `);
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    f.inspectPasteText('name: NewName\nx: y');
    // 默认不勾选已有值的字段；手动勾上
    f.toggleSelection(0);
    expect(f.selectedIndices.value.has(0)).toBe(true);
    f.confirmFill();
    const input = document.querySelector<HTMLInputElement>('input[name=name]')!;
    expect(input.value).toBe('NewName');
    f.undoLastFill();
    expect(input.value).toBe('Original');
    expect(f.lastFillRecords.value).toHaveLength(0);
    expect(f.toastVisible.value).toBe(false);
  });

  it.each(['edited', 'readonly', 'disabled', 'outside', 'excluded', 'opt-out', 'retargeted'])(
    'undo keeps a field that became %s after confirmation',
    (reason) => {
      const root = mountForm('<div id="form"><input name="name"><input name="age"></div>');
      const [name, age] = root.querySelectorAll('input');
      const { deps, setOptions } = makeDeps({ target: '#form' });
      const f = useFormAutoFill(deps);
      f.inspectPasteText('name: Alice\nage: 30');
      expect(f.confirmFill()).toEqual({ filled: 2, failed: 0 });
      const changed = vi.fn();
      name.addEventListener('input', changed);
      if (reason === 'edited') name.value = 'Corrected';
      if (reason === 'readonly') name.readOnly = true;
      if (reason === 'disabled') name.disabled = true;
      if (reason === 'outside') root.appendChild(name);
      if (reason === 'excluded') setOptions({ target: '#form', excludeSelectors: ['[name=name]'] });
      if (reason === 'opt-out') name.setAttribute('data-ai-fill-ignore', '');
      if (reason === 'retargeted') setOptions({});
      f.undoLastFill();
      expect(name.value).toBe(reason === 'edited' ? 'Corrected' : 'Alice');
      expect(changed).not.toHaveBeenCalled();
      expect(age.value).toBe(reason === 'retargeted' ? '30' : '');
      expect(f.lastFillRecords.value).toHaveLength(0);
    },
  );

  it('consumes undo before callbacks and retains a new confirmed fill', () => {
    const root = mountForm('<input name="name"><input name="age">');
    const [name, age] = root.querySelectorAll('input');
    const f = useFormAutoFill(makeDeps().deps);
    f.inspectPasteText('name: Alice\nage: 30');
    expect(f.confirmFill().filled).toBe(2);
    const reentry = vi.fn(() => {
      f.undoLastFill();
      f.inspectPasteText('name: Bob\nage: 25');
      f.setAllSelections(true);
      f.confirmFill();
    });
    name.addEventListener('input', reentry, { once: true });
    f.undoLastFill();
    expect(reentry).toHaveBeenCalledOnce();
    expect([name.value, age.value]).toEqual(['Bob', '25']);
    expect(f.lastFillRecords.value).toHaveLength(2);
    expect(f.toastVisible.value).toBe(true);
    f.undoLastFill();
    expect([name.value, age.value]).toEqual(['', '30']);
  });

  it('does not undo a second field edited by a synchronous input listener', () => {
    const root = mountForm('<input name="name"><input name="age">');
    const [name, age] = root.querySelectorAll('input');
    const f = useFormAutoFill(makeDeps().deps);
    f.inspectPasteText('name: Alice\nage: 30');
    expect(f.confirmFill().filled).toBe(2);
    name.addEventListener('input', () => {
      age.value = '31';
    });
    f.undoLastFill();
    expect([name.value, age.value]).toEqual(['', '31']);
  });

  it('retains the newest undo if an input listener confirms another preview', () => {
    const root = mountForm('<input name="name"><input name="age">');
    const [name, age] = root.querySelectorAll('input');
    const f = useFormAutoFill(makeDeps().deps);
    f.inspectPasteText('name: Alice\nage: 30');
    name.addEventListener(
      'input',
      () => {
        f.inspectPasteText('name: Bob\nage: 40');
        f.setAllSelections(true);
        f.confirmFill();
      },
      { once: true },
    );
    f.confirmFill();
    expect([name.value, age.value]).toEqual(['Bob', '40']);
    f.undoLastFill();
    expect([name.value, age.value]).toEqual(['Alice', '']);
  });

  it('checks target membership again after the first write dispatches events', () => {
    const root = mountForm('<section id="scope"><input name="name"><input name="age"></section>');
    const [name, age] = root.querySelectorAll('input');
    const f = useFormAutoFill(makeDeps({ target: '#scope' }).deps);
    f.inspectPasteText('name: Alice\nage: 30');
    name.addEventListener('input', () => root.appendChild(age), { once: true });
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 1 });
    expect(age.value).toBe('');
  });

  it('confirmFill is a no-op when no selection', () => {
    mountForm(`<input name="name" />`);
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    f.inspectPasteText('name: Alice\nx: y');
    f.setAllSelections(false);
    const r = f.confirmFill();
    expect(r.filled).toBe(0);
    expect(document.querySelector<HTMLInputElement>('input[name=name]')!.value).toBe('');
  });

  it('does not overwrite a value edited after preview and allows a fresh confirmation', async () => {
    const root = mountForm('<input name="name" />');
    const input = root.querySelector('input')!;
    const f = useFormAutoFill(makeDeps().deps);
    await f.triggerFromText('name: Alice');
    input.value = 'Bob';
    const write = vi.fn();
    input.addEventListener('input', write);
    expect(f.confirmFill()).toEqual({ filled: 0, failed: 1 });
    expect(input.value).toBe('Bob');
    expect(write).not.toHaveBeenCalled();
    await f.triggerFromText('name: Alice');
    expect(f.selectedIndices.value.size).toBe(0);
    f.toggleSelection(0);
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 0 });
    expect(input.value).toBe('Alice');
    expect(f.confirmFill()).toEqual({ filled: 0, failed: 0 });
    f.undoLastFill();
    expect(input.value).toBe('Bob');
  });

  it('does not fall back to the whole page when the configured form is missing', async () => {
    const root = mountForm('<input name="name" />');
    const f = useFormAutoFill(makeDeps({ target: '#order' }).deps);
    await f.triggerFromText('name: Alice');
    expect(f.availableFields.value).toHaveLength(0);
    f.confirmFill();
    expect(root.querySelector('input')!.value).toBe('');
  });

  it('refuses stale confirmation when the target moves out of scope or is locked', () => {
    const root = mountForm('<form id="order"><input name="name" /><input name="age" /></form>');
    const f = useFormAutoFill(makeDeps({ target: '#order' }).deps);
    f.inspectPasteText('name: Alice\nage: 30');
    const inputs = Array.from(root.querySelectorAll('input'));
    root.appendChild(inputs[0]!);
    inputs[1]!.readOnly = true;
    expect(f.confirmFill()).toEqual({ filled: 0, failed: 2 });
    expect(inputs.map((i) => i.value)).toEqual(['', '']);
  });

  it('does not carry a confirmation into another preview opened by an input listener', () => {
    const root = mountForm('<input name="name" /><input name="age" />');
    const f = useFormAutoFill(makeDeps().deps);
    f.inspectPasteText('name: Alice\nage: 30');
    const inputs = root.querySelectorAll('input');
    inputs[0]!.addEventListener('input', () => {
      f.inspectPasteText('name: Bob\nage: 40');
    });
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 1 });
    expect(inputs[1]!.value).toBe('');
    expect(f.dialogOpen.value).toBe(true);
    expect(f.matches.value[1]!.pair.value).toBe('40');
    f.closeDialog();
  });

  it('respects a host value change during a confirmed batch', () => {
    const root = mountForm('<input name="name" /><input name="age" />');
    const f = useFormAutoFill(makeDeps().deps);
    f.inspectPasteText('name: Alice\nage: 30');
    const inputs = root.querySelectorAll('input');
    inputs[0]!.addEventListener('input', () => {
      inputs[1]!.value = '42';
    });
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 1 });
    expect(inputs[1]!.value).toBe('42');
  });

  it('closeDialog clears matches and selection', () => {
    mountForm(`<input name="x" /><input name="y" />`);
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    f.inspectPasteText('x: 1\ny: 2');
    expect(f.dialogOpen.value).toBe(true);
    f.closeDialog();
    expect(f.dialogOpen.value).toBe(false);
    expect(f.matches.value).toHaveLength(0);
    expect(f.selectedIndices.value.size).toBe(0);
  });
});

describe('useFormAutoFill - overrideMatch', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('manually re-assigns pair to a different field', () => {
    mountForm(`
      <input name="first_name" />
      <input name="city" />
    `);
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    f.inspectPasteText('totallyUnknown: Alice\nx: y');
    expect(f.matches.value[0]!.field).toBeNull();
    const cityField = f.availableFields.value.find(
      (fl) => (fl.el as HTMLInputElement).name === 'city',
    );
    f.overrideMatch(0, cityField!.id);
    expect(f.matches.value[0]!.field?.id).toBe(cityField!.id);
  });

  it('clears assignment when fieldId is null', () => {
    mountForm(`<input name="name" /><input name="age" />`);
    const { deps } = makeDeps();
    const f = useFormAutoFill(deps);
    f.inspectPasteText('name: Alice\nage: 30');
    expect(f.matches.value[0]!.field).not.toBeNull();
    f.overrideMatch(0, null);
    expect(f.matches.value[0]!.field).toBeNull();
  });
});

describe('useFormAutoFill - synonyms', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('uses host-provided synonyms', () => {
    mountForm(`<input name="cust" />`);
    const { deps } = makeDeps({
      synonyms: { customerAlias: ['cust', '客户'] },
    });
    const f = useFormAutoFill(deps);
    f.inspectPasteText('客户: Alice\nfoo: bar');
    expect(f.matches.value[0]!.field).not.toBeNull();
  });

  it('respects disableBuiltinSynonyms', () => {
    mountForm(`<input name="phone" />`);
    const { deps } = makeDeps({ disableBuiltinSynonyms: true });
    const f = useFormAutoFill(deps);
    f.inspectPasteText('电话: 138\nfoo: bar');
    expect(f.matches.value[0]!.strategy).not.toBe('synonym');
  });
});

describe('useFormAutoFill - LLM fallback hint', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('sets llmFallbackHinted when allowLlmFallback and any unmatched', () => {
    mountForm(`<input name="name" />`);
    const { deps } = makeDeps({ allowLlmFallback: true });
    const f = useFormAutoFill(deps);
    f.inspectPasteText('zzz: 1\nyyy: 2');
    expect(f.llmFallbackHinted.value).toBe(true);
  });

  it('does not set hint when allowLlmFallback=false', () => {
    mountForm(`<input name="name" />`);
    const { deps } = makeDeps({ allowLlmFallback: false });
    const f = useFormAutoFill(deps);
    f.inspectPasteText('zzz: 1\nyyy: 2');
    expect(f.llmFallbackHinted.value).toBe(false);
  });
});

describe('useFormAutoFill - table mode (Phase 2)', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  function mountTableForm() {
    document.body.innerHTML = '';
    const root = document.createElement('div');
    root.innerHTML = `
      <div data-ai-fillable-row="r0">
        <input name="name" />
        <input name="phone" />
        <input name="email" />
      </div>
      <div data-ai-fillable-row="r1">
        <input name="name" />
        <input name="phone" />
        <input name="email" />
      </div>
    `;
    document.body.appendChild(root);
  }

  it('enters table mode for a TSV paste with [data-ai-fillable-row]', () => {
    mountTableForm();
    const { deps } = makeDeps({ tableMode: true });
    const f = useFormAutoFill(deps);
    const opened = f.inspectPasteText('姓名\t电话\t邮箱\n张三\t138\ta@x.com\n李四\t139\tb@x.com');
    expect(opened).toBe(true);
    expect(f.mode.value).toBe('table');
    expect(f.tableInfo.value).toEqual({
      headers: ['姓名', '电话', '邮箱'],
      dataRowCount: 2,
      formRowCount: 2,
      truncatedRows: 0,
    });
    // 2 rows × 3 cols = 6 synthetic pairs
    expect(f.matches.value).toHaveLength(6);
  });

  it('undo skips a recycled row while restoring the other original row', () => {
    mountTableForm();
    const f = useFormAutoFill(makeDeps({ tableMode: true }).deps);
    f.inspectPasteText('姓名\t电话\n张三\t138\n李四\t139');
    expect(f.confirmFill().filled).toBe(4);
    const [first, second] = document.querySelectorAll('[data-ai-fillable-row]');
    first.setAttribute('data-ai-fillable-row', 'other');
    f.undoLastFill();
    expect(first.querySelector('input')!.value).toBe('张三');
    expect(second.querySelector('input')!.value).toBe('');
  });

  it('falls back to pair mode when no row containers present', () => {
    document.body.innerHTML = '';
    const root = document.createElement('div');
    root.innerHTML = `<input name="name" /><input name="age" />`;
    document.body.appendChild(root);
    const { deps } = makeDeps({ tableMode: true });
    const f = useFormAutoFill(deps);
    const opened = f.inspectPasteText('name: A\nage: 1');
    expect(opened).toBe(true);
    expect(f.mode.value).toBe('pair');
    expect(f.tableInfo.value).toBeNull();
  });

  it('truncates extra data rows and reports truncatedRows', () => {
    mountTableForm();
    const { deps } = makeDeps({ tableMode: true });
    const f = useFormAutoFill(deps);
    f.inspectPasteText('姓名\t电话\n张三\t1\n李四\t2\n王五\t3\n赵六\t4');
    expect(f.mode.value).toBe('table');
    expect(f.tableInfo.value?.dataRowCount).toBe(4);
    expect(f.tableInfo.value?.formRowCount).toBe(2);
    expect(f.tableInfo.value?.truncatedRows).toBe(2);
    expect(f.matches.value).toHaveLength(4); // only fits 2 rows × 2 cols
  });

  it('requires separate approvals for adding empty rows and filling their fields', async () => {
    document.body.innerHTML = '';
    const root = document.createElement('div');
    root.innerHTML = `
      <div data-ai-fillable-row="r0">
        <input name="name" />
        <input name="phone" />
      </div>
    `;
    document.body.appendChild(root);
    let addCount = 0;
    const onAddRow = () => {
      addCount++;
      const r = document.createElement('div');
      r.setAttribute('data-ai-fillable-row', `r${addCount}`);
      r.innerHTML = `<input name="name" /><input name="phone" />`;
      root.appendChild(r);
    };
    const onRowsMissing = vi.fn<NonNullable<TableModeOptions['onRowsMissing']>>();
    const { deps } = makeDeps({ tableMode: { onAddRow, onRowsMissing } });
    const f = useFormAutoFill(deps);
    await f.triggerFromText('姓名\t电话\n张三\t1\n李四\t2\n王五\t3');
    expect(f.dialogOpen.value).toBe(true);
    expect(f.tableInfo.value?.truncatedRows).toBe(2);
    expect(addCount).toBe(0);
    f.toggleSelection(1);
    const request = onRowsMissing.mock.calls[0]![0];
    expect(request.count).toBe(2);
    await Promise.all([request.confirm(), request.confirm()]);
    expect(addCount).toBe(2);
    expect(f.tableInfo.value?.formRowCount).toBe(3);
    expect(f.tableInfo.value?.truncatedRows).toBe(0);
    expect(f.matches.value).toHaveLength(6); // 3 rows × 2 cols
    expect(f.selectedIndices.value.has(1)).toBe(false);
    expect(Array.from(root.querySelectorAll('input')).every((el) => !el.value)).toBe(true);
    expect(f.confirmFill()).toEqual({ filled: 5, failed: 0 });
    expect(Array.from(root.querySelectorAll('input'), (el) => el.value)).toEqual([
      '张三',
      '',
      '李四',
      '2',
      '王五',
      '3',
    ]);
  });

  it('never adds rows just from a paste, a rejection, or confirming existing fields', async () => {
    mountTableForm();
    const onAddRow = vi.fn();
    const f = useFormAutoFill(makeDeps({ tableMode: { onAddRow } }).deps);
    const data = '姓名\t电话\n张三\t1\n李四\t2\n王五\t3';
    f.inspectPasteText(data);
    f.closeDialog();
    await f.triggerFromText(data);
    expect(f.confirmFill()).toEqual({ filled: 4, failed: 0 });
    expect(onAddRow).not.toHaveBeenCalled();
  });

  it('supports an empty table and invalidates an old add-row action on close or replacement', async () => {
    const root = mountForm('<div id="rows"></div>');
    const onAddRow = vi.fn(() => {
      root
        .querySelector('#rows')!
        .insertAdjacentHTML(
          'beforeend',
          '<div data-ai-fillable-row><input name="name"><input name="phone"></div>',
        );
    });
    const onRowsMissing = vi.fn<NonNullable<TableModeOptions['onRowsMissing']>>();
    const f = useFormAutoFill(
      makeDeps({ target: '#rows', tableMode: { onAddRow, onRowsMissing } }).deps,
    );
    const data = '姓名\t电话\n张三\t1\n李四\t2';
    await f.triggerFromText(data);
    const first = onRowsMissing.mock.calls[0]![0];
    expect(first.count).toBe(2);
    f.closeDialog();
    await f.triggerFromText(data);
    const second = onRowsMissing.mock.calls[1]![0];
    await f.triggerFromText(data);
    expect(first.signal.aborted).toBe(true);
    expect(second.signal.aborted).toBe(true);
    await first.confirm();
    await second.confirm();
    expect(onAddRow).not.toHaveBeenCalled();
    await onRowsMissing.mock.calls[2]![0].confirm();
    expect(onAddRow).toHaveBeenCalledTimes(2);
    expect(f.tableInfo.value?.truncatedRows).toBe(0);
    expect(f.matches.value).toHaveLength(4);
    f.closeDialog();
    expect(Array.from(root.querySelectorAll('input')).every((el) => !el.value)).toBe(true);
  });

  it('stops an authorized batch on cancellation, without retrying or reopening its preview', async () => {
    mountTableForm();
    let release!: () => void;
    const onAddRow = vi.fn(
      () =>
        new Promise<void>((resolve) => {
          release = resolve;
        }),
    );
    const onRowsMissing = vi.fn<NonNullable<TableModeOptions['onRowsMissing']>>();
    const f = useFormAutoFill(makeDeps({ tableMode: { onAddRow, onRowsMissing } }).deps);
    f.inspectPasteText('姓名\t电话\n张三\t1\n李四\t2\n王五\t3\n赵六\t4');
    await Promise.resolve();
    const request = onRowsMissing.mock.calls[0]![0];
    const pending = request.confirm();
    expect(f.confirmFill()).toEqual({ filled: 0, failed: 0 });
    f.closeDialog();
    expect(request.signal.aborted).toBe(true);
    release();
    await pending;
    await request.confirm();
    expect(onAddRow).toHaveBeenCalledOnce();
    expect(f.dialogOpen.value).toBe(false);
  });

  it('cannot write from a synchronous abort listener when a preview is rejected', async () => {
    mountTableForm();
    const onAddRow = vi.fn();
    const onRowsMissing = vi.fn<NonNullable<TableModeOptions['onRowsMissing']>>();
    const f = useFormAutoFill(makeDeps({ tableMode: { onAddRow, onRowsMissing } }).deps);
    await f.triggerFromText('姓名\t电话\n张三\t1\n李四\t2\n王五\t3');
    const request = onRowsMissing.mock.calls[0]![0];
    request.signal.addEventListener('abort', () => f.confirmFill());
    f.closeDialog();
    expect(Array.from(document.querySelectorAll('input')).every((el) => !el.value)).toBe(true);
    expect(onAddRow).not.toHaveBeenCalled();
  });

  it('invalidates a stale row request when the target form changes', async () => {
    const root = mountForm('<div id="rows"></div>');
    const onAddRow = vi.fn();
    const onRowsMissing = vi.fn<NonNullable<TableModeOptions['onRowsMissing']>>();
    const f = useFormAutoFill(
      makeDeps({ target: '#rows', tableMode: { onAddRow, onRowsMissing } }).deps,
    );
    await f.triggerFromText('姓名\t电话\n张三\t1\n李四\t2');
    const request = onRowsMissing.mock.calls[0]![0];
    const initial = root.querySelector('#rows')!;
    initial.remove();
    await request.confirm();
    root.appendChild(initial);
    await request.confirm();
    expect(onAddRow).not.toHaveBeenCalled();
    expect(request.signal.aborted).toBe(true);
  });

  it('does not repeat a failed or ineffective row insertion', async () => {
    mountTableForm();
    const onAddRow = vi.fn();
    const onRowsMissing = vi.fn<NonNullable<TableModeOptions['onRowsMissing']>>();
    const f = useFormAutoFill(makeDeps({ tableMode: { onAddRow, onRowsMissing } }).deps);
    await f.triggerFromText('姓名\t电话\n张三\t1\n李四\t2\n王五\t3\n赵六\t4');
    const request = onRowsMissing.mock.calls[0]![0];
    await request.confirm();
    await request.confirm();
    expect(onAddRow).toHaveBeenCalledOnce();
    expect(f.tableInfo.value?.truncatedRows).toBe(2);
    expect(onRowsMissing).toHaveBeenCalledOnce();
  });

  it('fills all rows correctly when user confirms', () => {
    mountTableForm();
    const { deps } = makeDeps({ tableMode: true });
    const f = useFormAutoFill(deps);
    f.inspectPasteText('姓名\t电话\t邮箱\n张三\t138\ta@x.com\n李四\t139\tb@x.com');
    f.confirmFill();
    const inputs = Array.from(
      document.querySelectorAll<HTMLInputElement>('[data-ai-fillable-row] input'),
    );
    const values = inputs.map((i) => i.value);
    expect(values).toEqual(['张三', '138', 'a@x.com', '李四', '139', 'b@x.com']);
  });

  it('writes a manual correction only to its own row after confirmation', () => {
    mountTableForm();
    const f = useFormAutoFill(makeDeps({ tableMode: true }).deps);
    f.inspectPasteText('姓名\t其他\n张三\ta@example.test\n李四\tb@example.test');
    const emails = Array.from(document.querySelectorAll<HTMLInputElement>('[name=email]'));
    const second = f.availableFields.value.find((field) => field.el === emails[1])!;
    f.overrideMatch(3, second.id);
    f.setAllSelections(false);
    f.toggleSelection(3);
    expect(emails.map((el) => el.value)).toEqual(['', '']);
    expect(f.confirmFill()).toEqual({ filled: 1, failed: 0 });
    expect(emails.map((el) => el.value)).toEqual(['', 'b@example.test']);
    f.undoLastFill();
    expect(emails.map((el) => el.value)).toEqual(['', '']);
  });

  it('rejects fields moved between existing table rows after preview', () => {
    mountTableForm();
    const f = useFormAutoFill(makeDeps({ tableMode: true }).deps);
    f.inspectPasteText('姓名\t电话\n张三\t138\n李四\t139');
    const rows = document.querySelectorAll('[data-ai-fillable-row]');
    const phones = document.querySelectorAll<HTMLInputElement>('[name=phone]');
    rows[1]!.appendChild(phones[0]!);
    rows[0]!.appendChild(phones[1]!);
    expect(f.confirmFill()).toEqual({ filled: 2, failed: 2 });
    expect(Array.from(phones, (el) => el.value)).toEqual(['', '']);
  });

  it.each(['confirm', 'undo'])('stops writing a row recycled during %s', (stage) => {
    mountTableForm();
    const f = useFormAutoFill(makeDeps({ tableMode: true }).deps);
    f.inspectPasteText('姓名\t电话\n张三\t138\n李四\t139');
    const [first, second] = document.querySelectorAll('[data-ai-fillable-row]');
    if (stage === 'undo') expect(f.confirmFill().filled).toBe(4);
    const previous = Array.from(second.querySelectorAll('input'), (el) => el.value);
    first.querySelector('input')!.addEventListener(
      'input',
      () => {
        second.setAttribute('data-ai-fillable-row', 'replacement');
      },
      { once: true },
    );
    if (stage === 'confirm') expect(f.confirmFill()).toEqual({ filled: 2, failed: 2 });
    else f.undoLastFill();
    expect(Array.from(second.querySelectorAll('input'), (el) => el.value)).toEqual(previous);
  });

  it('rejects a recycled row when refreshing a preview after adding a row', async () => {
    mountTableForm();
    const first = document.querySelector('[data-ai-fillable-row]')!;
    const onRowsMissing = vi.fn<NonNullable<TableModeOptions['onRowsMissing']>>();
    const onAddRow = vi.fn(() => {
      first.setAttribute('data-ai-fillable-row', 'replacement');
      const next = first.cloneNode(true) as HTMLElement;
      next.setAttribute('data-ai-fillable-row', 'r2');
      first.parentElement!.appendChild(next);
    });
    const f = useFormAutoFill(makeDeps({ tableMode: { onAddRow, onRowsMissing } }).deps);
    await f.triggerFromText('姓名\t电话\n张三\t138\n李四\t139\n王五\t140');
    await onRowsMissing.mock.calls[0]![0].confirm();
    f.confirmFill();
    expect(first.querySelector('input')!.value).toBe('');
  });

  it('rejects cross-row manual and AI mappings and discards canceled previews', async () => {
    mountTableForm();
    const requestLlm = vi.fn(async () => JSON.stringify([{ index: 3, fieldId: wrongRow }]));
    const f = useFormAutoFill({
      ...makeDeps({ tableMode: true, allowLlmFallback: true }).deps,
      requestLlm,
    });
    f.inspectPasteText('姓名\t其他\n张三\ta@example.test\n李四\tb@example.test');
    const wrongRow = f.availableFields.value[2]!.id;
    f.overrideMatch(3, wrongRow);
    expect(f.matches.value[3]!.field).toBeNull();
    await f.matchWithLlm();
    expect(requestLlm).toHaveBeenCalledOnce();
    expect(f.llmError.value).toContain('跨行');
    expect(f.matches.value[3]!.field).toBeNull();
    f.closeDialog();
    expect(f.confirmFill()).toEqual({ filled: 0, failed: 0 });
    expect(Array.from(document.querySelectorAll('input')).every((el) => !el.value)).toBe(true);
  });

  it('tableMode disabled by default — TSV paste goes to pair mode', () => {
    mountTableForm();
    const { deps } = makeDeps({}); // no tableMode option
    const f = useFormAutoFill(deps);
    f.inspectPasteText('姓名\t电话\n张三\t1\n李四\t2');
    expect(f.mode.value).toBe('pair');
    expect(f.tableInfo.value).toBeNull();
  });
});

describe('useFormAutoFill - clipboard fallback', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('reads navigator.clipboard when text is empty', async () => {
    mountForm(`<input name="name" />`);
    const readText = vi.fn().mockResolvedValue('name: FromClipboard');
    const original = (globalThis.navigator as Navigator).clipboard;
    Object.defineProperty(globalThis.navigator, 'clipboard', {
      value: { readText },
      configurable: true,
    });
    try {
      const { deps } = makeDeps();
      const f = useFormAutoFill(deps);
      const ok = await f.triggerFromText('');
      expect(ok).toBe(true);
      expect(readText).toHaveBeenCalled();
    } finally {
      Object.defineProperty(globalThis.navigator, 'clipboard', {
        value: original,
        configurable: true,
      });
    }
  });

  it('returns false when clipboard fails AND text is empty', async () => {
    const original = (globalThis.navigator as Navigator).clipboard;
    Object.defineProperty(globalThis.navigator, 'clipboard', {
      value: {
        readText: vi.fn().mockRejectedValue(new Error('not allowed')),
      },
      configurable: true,
    });
    try {
      const { deps } = makeDeps();
      const f = useFormAutoFill(deps);
      const ok = await f.triggerFromText('');
      expect(ok).toBe(false);
    } finally {
      Object.defineProperty(globalThis.navigator, 'clipboard', {
        value: original,
        configurable: true,
      });
    }
  });
});
