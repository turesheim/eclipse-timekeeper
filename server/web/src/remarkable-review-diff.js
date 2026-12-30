import {button, node} from './account-ui.js';
import {t} from './i18n.js';

const message = (key, values) => t('remarkable.' + key, values);

function side(name, first, lines) {
  const column = node('div', undefined, 'remarkable-' + name);
  const label = node('div', message(name + '_text'), 'small fw-semibold');
  column.append(label);
  if (!lines.length) column.append(node('div', message('no_lines'), 'small fst-italic'));
  for (const [index, text] of lines.entries()) {
    const row = node('div', undefined, 'remarkable-diff-line font-monospace');
    const number = node('span', String(first + index) + (name === 'local' ? ' −' : ' +'));
    number.setAttribute('aria-hidden', 'true');
    row.append(number, node('span', text || '\u00a0'));
    column.append(row);
  }
  return column;
}

/** Each choice acts on the immutable comparison. Free typing takes ownership of the entire draft. */
export function reviewDiff(plan, choose) {
  const diff = node('div', undefined, 'remarkable-diff');
  const summary = node('p', undefined, 'small mb-2');
  summary.setAttribute('aria-live', 'polite');
  diff.append(summary);
  const actions = [];
  for (const [index, hunk] of plan.hunks.entries()) {
    const group = node('div', undefined, 'remarkable-hunk');
    const heading = node('h3', message('difference', {number:index + 1}), 'h6 mb-0');
    heading.id = 'remarkable-change-' + index;
    group.setAttribute('role','group');
    group.setAttribute('aria-labelledby', heading.id);
    const header = node('div', undefined, 'remarkable-hunk-header');
    const key = hunk.suggested ? 'changed_' + hunk.suggested : 'changed_both';
    header.append(heading, node('span', message(key), 'small text-body-secondary'));
    const sides = node('div', undefined, 'remarkable-diff-sides');
    sides.append(side('local', hunk.left, hunk.local), side('cloud', hunk.right, hunk.cloud));
    group.append(header);
    if (!hunk.suggested && hunk.before.length) {
      const original = node('details', undefined, 'small px-2 py-1');
      original.append(node('summary', message('common_text')),
        node('pre', hunk.before.join('\n'), 'font-monospace mb-0'));
      group.append(original);
    }
    group.append(sides);
    if (choose) {
      const options = node('div', undefined, 'd-flex gap-2 flex-wrap p-2');
      for (const value of ['local','cloud','both']) {
        if (value === 'both' && (!hunk.local.length || !hunk.cloud.length)) continue;
        const action = button(message('include_' + value), () => choose(hunk, value),
          'btn btn-sm btn-outline-secondary');
        actions.push({action,hunk,value});
        options.append(action);
      }
      group.append(options);
    }
    diff.append(group);
  }
  function update(manual, locked) {
    if (!choose) {
      summary.textContent = message('readonly_diff');
      return;
    }
    for (const {action,hunk,value} of actions) {
      action.disabled = locked || manual;
      const selected = !manual && hunk.choice === value;
      action.setAttribute('aria-pressed', String(selected));
      action.classList.toggle('btn-primary',selected);
      action.classList.toggle('btn-outline-secondary',!selected);
    }
    const pending = plan.hunks.filter(hunk => !hunk.choice).length;
    const hint = message(manual ? 'manual_diff' : pending ? 'pending_diff' : 'ready_diff', {pending});
    if (summary.textContent !== hint) summary.textContent = hint;
  }
  return {diff,update};
}
