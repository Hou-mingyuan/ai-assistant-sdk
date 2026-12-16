import { afterEach, describe, expect, it, vi } from 'vitest';
import { choiceToken, prepareChoices } from './choiceValue';
import { fillField } from './filler';
import { scanFormFields } from './scanner';

function colors(extra: string) {
  document.body.innerHTML =
    '<select multiple name="colors"><option selected value="old">原值</option>' +
    '<option value="red">红色</option><option value="blue">蓝色</option>' +
    '<option value="green">绿色</option>' +
    extra +
    '</select>';
  return scanFormFields()[0];
}

afterEach(() => {
  document.body.innerHTML = '';
});

describe('multi-choice separators', () => {
  it.each(['red,blue;green', 'green,red,blue', 'green； RED , blue ', 'red,blue'])(
    'refuses an embedded composite value in %s without changing the form',
    (raw) => {
      const field = colors('<option value="red,blue">组合色</option>');
      const events = vi.fn();
      field.el.addEventListener('input', events);
      field.el.addEventListener('change', events);
      expect(fillField(field, raw).success).toBe(false);
      expect((field.el as HTMLSelectElement).value).toBe('old');
      expect(events).not.toHaveBeenCalled();
    },
  );

  it('detects an embedded composite label in a checkbox group', () => {
    document.body.innerHTML = ['红色', '蓝色', '绿色', '红色、蓝色']
      .map(
        (text, i) =>
          '<label><input type="checkbox" name="c" value="' + i + '">' + text + '</label>',
      )
      .join('');
    const field = scanFormFields()[0];
    expect(prepareChoices(field, '绿色|红色、蓝色').issue).toBe('ambiguousChoice');
  });

  it.each([{ combo: ['red;green'] }, { 'red;green': ['combo'] }, { 组合色: ['RED;GREEN'] }])(
    'rejects composite host aliases in either direction %j',
    (aliases) => {
      const field = colors('<option value="combo">组合色</option>');
      expect(prepareChoices(field, 'red;green;blue', aliases).issue).toBe('ambiguousChoice');
    },
  );

  it('allows an explicit alternate separator, unrelated aliases and full token matches only', () => {
    const field = colors(
      '<option value="red,blue">组合色</option><option value="red;blu">其他</option>',
    );
    const plan = prepareChoices(field, 'red;blue;green', { missing: ['blue;green'] });
    expect(plan.selectedIndices).toEqual([1, 2, 3]);
    expect(prepareChoices(field, '组合色;green').selectedIndices).toEqual([3, 4]);
  });

  it.each(['red,red', 'red;红色', 'red、rouge'])('refuses repeated choices in %s', (raw) => {
    expect(prepareChoices(colors(''), raw, { red: ['rouge'] }).issue).toBe('ambiguousChoice');
  });

  it('disables whitespace-only placeholders for both pasted input and correction buttons', () => {
    const field = colors('<option value=" 　 ">请选择</option>');
    expect(choiceToken(field, field.options[4])).toBeNull();
    expect(prepareChoices(field, 'red;请选择').issue).toBe('disabledChoice');
    expect(fillField(field, '请选择').success).toBe(false);
    expect((field.el as HTMLSelectElement).value).toBe('old');
  });
});
