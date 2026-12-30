import {t} from './i18n.js';

/** Inert, keyboard-scrollable comparison for both saved revisions and notebook merges. */
export function revisionView(label = t('markdown.comparison')) {
  const diff = document.createElement('pre');
  diff.className = 'markdown-revision-diff';
  diff.tabIndex = 0;
  diff.setAttribute('role', 'region');
  diff.setAttribute('aria-label', label);
  return diff;
}

export function showRevisionDiff(diff, comparison) {
  diff.replaceChildren();
  for (const hunk of comparison.hunks) {
    const heading = document.createElement('span');
    heading.textContent = `@@ -${hunk.oldStart},${hunk.oldCount} +${hunk.newStart},${hunk.newCount} @@`;
    heading.className = 'markdown-diff-hunk';
    diff.append(heading);
    for (const row of hunk.rows) {
      const line = document.createElement('span');
      line.className = 'markdown-diff-' + row.kind;
      line.dataset.diff = row.kind;
      const marker = document.createElement('span');
      marker.textContent = row.kind === 'added' ? '+ ' : row.kind === 'removed' ? '− ' : '  ';
      marker.setAttribute('aria-hidden', 'true');
      line.append(marker);
      if (row.kind !== 'context') {
        const label = document.createElement('span');
        label.className = 'visually-hidden';
        label.textContent = t('markdown.diff_' + row.kind) + ': ';
        line.append(label);
      }
      line.append(document.createTextNode(row.text));
      diff.append(line);
    }
  }
  if (!comparison.hunks.length) diff.textContent = t('markdown.no_differences');
  diff.scrollTop = 0;
}
