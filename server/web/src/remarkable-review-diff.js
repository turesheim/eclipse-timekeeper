import {button, node} from './account-ui.js';
import {t} from './i18n.js';
import {revisionView,showRevisionDiff} from './revision-view.js';
import {revisionRange} from './revision-diff.js';

const message = (key, values) => t('remarkable.' + key, values);

/** Each choice acts on the immutable comparison. Free typing takes ownership of the entire draft. */
export function reviewDiff(plan, choose) {
  const diff = node('div', undefined, 'remarkable-diff');
  const summary = node('p', undefined, 'small mb-2');
  summary.setAttribute('aria-live', 'polite');
  const legend = node('div', message('diff_legend'), 'small fw-semibold');
  diff.append(summary, legend);
  const lineChoices = [];
  for (const [index, hunk] of plan.hunks.entries()) {
    const group = node('div', undefined, 'remarkable-hunk');
    const heading = node('h3', message('difference', {number:index + 1}), 'h6 mb-0');
    heading.id = 'remarkable-change-' + index;
    group.setAttribute('role','group');
    group.setAttribute('aria-labelledby', heading.id);
    const header = node('div', undefined, 'remarkable-hunk-header');
    const key = hunk.suggested ? 'changed_' + hunk.suggested : 'changed_both';
    header.append(heading, node('span', message(key), 'small text-body-secondary'));
    const view = revisionView(message('diff_label',{number:index + 1}));
    showRevisionDiff(view, revisionRange(hunk.local, hunk.cloud, hunk.left, hunk.right, hunk.leading, hunk.trailing));
    group.append(header);
    if (!hunk.suggested) {
      const original = node('details', undefined, 'small px-2 py-1');
      original.open = true;
      original.append(node('summary', message('common_text')), hunk.before.length
        ? node('pre', hunk.before.join('\n'), 'font-monospace mb-0')
        : node('p', message('no_text'), 'hint mb-0'));
      group.append(original);
    }
    group.append(view);
    if (choose) {
      const options = node('div', undefined, 'd-flex gap-2 flex-wrap p-2');
      const actions = [];
      for (const value of ['local','cloud','both']) {
        if (value === 'both' && (!hunk.local.length || !hunk.cloud.length)) continue;
        const action = button(message('include_' + value), () => choose(hunk, value),
          'btn btn-sm btn-outline-secondary');
        actions.push({action,value});
        options.append(action);
      }
      lineChoices.push({options,actions,hunk});
      group.append(options);
    }
    diff.append(group);
  }
  function update({manual, locked, decision}) {
    if (!choose) {
      summary.textContent = message('readonly_diff');
      return;
    }
    for (const {options,actions,hunk} of lineChoices) {
      options.classList.toggle('d-none', !!decision);
      for (const {action,value} of actions) {
        action.disabled = locked || manual || !!decision;
        const selected = !decision && !manual && hunk.choice === value;
        action.setAttribute('aria-pressed', String(selected));
        action.classList.toggle('btn-primary',selected);
        action.classList.toggle('btn-outline-secondary',!selected);
      }
    }
    const pending = plan.hunks.filter(hunk => !hunk.choice).length;
    const hint = decision || message(manual ? 'manual_diff' : pending ? 'pending_diff' : 'ready_diff', {pending});
    if (summary.textContent !== hint) summary.textContent = hint;
  }
  return {diff,update};
}
