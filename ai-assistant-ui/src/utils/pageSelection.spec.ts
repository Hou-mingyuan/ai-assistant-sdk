import { afterEach, describe, expect, it } from 'vitest';
import { collectPageContextText, collectSmartPageContext, hostText } from './pageContextDom';
import { collectPageSnapshotMarkdown } from './pageSnapshotDom';

const blocks = [{ selector: '#record', label: '订单' }];
afterEach(() => {
  document.body.replaceChildren();
  document.title = '';
  window.history.replaceState(null, '', '/');
});

describe('public page text', () => {
  it.each(['2,160.00元', '2026年12月5日', '2026-12-05', '12人', '１２人', '1.5倍', 'CASE-415'])(
    'does not expose a partial number in %s',
    (value) => {
      const prefix = '已核对 ';
      document.body.innerHTML = '<p id="record">' + prefix + value + ' 另一条内容</p>';
      const target = document.querySelector('#record')!;
      for (let index = 1; index < value.length; index++) {
        const head = hostText(target, prefix.length + index + 1);
        expect(head).not.toMatch(/[0-9０-９]/);
      }
    },
  );
  it.each([
    '<p hidden>OMIT</p>',
    '<p hidden="until-found">OMIT</p>',
    '<p inert>OMIT</p>',
    '<p aria-hidden="true">OMIT</p>',
    '<section data-ai-private><p>OMIT</p></section>',
    '<div data-ai-context-ignore><p>OMIT</p></div>',
    '<div data-ai-fill-ignore>OMIT</div>',
    '<p style="display:none">OMIT</p>',
    '<p style="visibility:hidden">OMIT</p>',
    '<div style="opacity:0"><p>OMIT</p></div>',
    '<p style="content-visibility:hidden">OMIT</p>',
    '<div class="sr-only">OMIT</div>',
    '<div contenteditable><span>OMIT</span></div>',
    '<div role="textbox">OMIT</div>',
    '<details><summary>可见</summary><p>OMIT</p></details>',
    '<dialog>OMIT</dialog>',
    '<script type="application/json">OMIT</script>',
    '<style>.x{content:"OMIT"}</style>',
    '<textarea>OMIT</textarea>',
    '<option selected>OMIT</option>',
    '<select><option>OMIT</option></select>',
    '<output>OMIT</output>',
    '<div class="ai-assistant-wrapper">OMIT</div>',
    '<div data-ai-assistant-auto-mount>OMIT</div>',
    '<div class="ai-form-fill-overlay">OMIT</div>',
  ])('does not send or mutate %s', (markup) => {
    document.body.innerHTML = '<main id="record"><p>3人出差 2晚</p>' + markup + '</main>';
    const before = document.body.innerHTML;
    for (const collect of [collectPageContextText, collectSmartPageContext]) {
      const text = collect({ blocks });
      expect(text).toContain('3人出差 2晚');
      expect(text).not.toContain('OMIT');
    }
    expect(document.body.innerHTML).toBe(before);
  });

  it('skips private ancestors and chooses the first eligible match', () => {
    document.body.innerHTML =
      '<main hidden><section class="price">OLD-PRICE</section></main><section class="price">123.45 元</section>';
    expect(hostText(document.querySelector('.price')!)).toBe('');
    const text = collectPageContextText({ blocks: [{ selector: '.price', label: '金额' }] });
    expect(text).toContain('123.45 元');
    expect(text).not.toContain('OLD-PRICE');
  });
  it('does not read a page without an eligible configured block', () => {
    document.title = 'Sensitive heading';
    document.body.innerHTML = '<main>DO-NOT-EXPAND</main>';
    for (const selector of ['#missing', '[break', '']) {
      expect(collectSmartPageContext({ blocks: [{ selector, label: 'a' }] })).toBe('');
    }
  });
  it('keeps an origin but drops path IDs, query values, fragments and link destinations', () => {
    window.history.replaceState(null, '', '/account/PRIVATE-PATH?x=PRIVATE-QUERY#PRIVATE-FRAGMENT');
    document.body.innerHTML =
      '<main id="record"><p>订单 3</p><a href="/action?q=PRIVATE-LINK">查看明细</a></main>';
    document.title = '采购';
    for (const content of [collectSmartPageContext({ blocks }), collectPageSnapshotMarkdown()]) {
      expect(content).toContain('采购');
      expect(content).toContain(location.origin);
      expect(content).not.toContain('PRIVATE-');
    }
  });
  it('respects budgets including labels and markers, without splitting an emoji', () => {
    document.title = '甲'.repeat(512);
    document.body.innerHTML = '<article id="record"><p>' + '时代🌸'.repeat(105) + '</p></article>';
    for (const size of [0, 1, 15, 24, 64, 151, 320]) {
      for (const collect of [collectPageContextText, collectSmartPageContext]) {
        const s = collect({ blocks, maxTotalChars: size, maxCharsPerBlock: 100 });
        expect(s.length).toBeLessThanOrEqual(size);
        expect(s).not.toMatch(/[\ud800-\udfff]/u);
      }
      expect(collectPageSnapshotMarkdown({ maxChars: size }).length).toBeLessThanOrEqual(size);
    }
  });
  it('does not disclose hidden controls and private fields through local labels, table cells or links', () => {
    document.body.innerHTML =
      '<main><p>公共办理说明</p><input aria-label="公开" value="local-only"><input aria-label="验证码" value="OMIT-OTP"><div data-ai-private><table><tr><td>OMIT-CELL</td></tr></table><input value="OMIT-VALUE"><a href="/private">OMIT-LINK</a></div><div hidden><button>OMIT-ACTION</button><input value="OMIT"></div></main>';
    const text = collectPageSnapshotMarkdown();
    expect(text).toContain('公共办理说明');
    expect(text).toContain('local-only');
    expect(text).toContain('已隐藏');
    expect(text).not.toContain('OMIT');
  });
  it('does not throw or return fields from another element for unusual label IDs', () => {
    const input = document.createElement('input');
    input.id = 'a"][';
    input.setAttribute('aria-label', '验证码');
    input.value = 'OMIT';
    document.body.appendChild(input);
    expect(collectPageSnapshotMarkdown()).not.toContain('OMIT');
  });
});
