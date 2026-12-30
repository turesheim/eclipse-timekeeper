import {lineChanges} from './revision-diff.js';

// Represent each edit by the half-open range it replaces in the common text.
function edits(base, side, name) {
  const result = [];
  let start = 0, at = 0, added = 0;
  function flush() {
    const removed = at - start;
    if (removed === added) {
      // Adjacent paragraphs with different edits should be independently selectable.
      for (let i = start; i < at; i++) result.push({start:i,end:i + 1,added:1,name});
    } else result.push({start,end:at,added,name});
    added = 0;
  }
  for (const row of lineChanges(base, side)) {
    if (row.kind === 'added') added++;
    else if (row.kind === 'removed') at++;
    else {
      flush();
      start = ++at;
    }
  }
  flush();
  return result;
}

const same = (left, right) => left.length === right.length && left.every((line, index) => line === right[index]);

/** Build a complete draft or fall back to the full manual editor. Never merge a truncated display diff. */
export function mergePlan({common, local, cloud}) {
  if (common == null || local == null || cloud == null || common.length + local.length + cloud.length > 3000000)
    return null;
  const base = common.split('\n'), ours = local.split('\n'), theirs = cloud.split('\n');
  if (base.length + ours.length + theirs.length > 150000) return null;
  const changes = [...edits(base, ours, 'local'), ...edits(base, theirs, 'cloud')]
    .sort((a, b) => a.start - b.start || a.end - b.end);
  const parts = [], hunks = [];
  let at = 0, left = 0, right = 0, rows = 0;
  for (let i = 0; i < changes.length;) {
    const start = changes[i].start;
    let end = start;
    const delta = {local:0,cloud:0};
    // Include both sides of an insertion at the same boundary. Keep adjacent replacements separate.
    do {
      const change = changes[i++];
      end = Math.max(end, change.end);
      delta[change.name] += change.added - (change.end - change.start);
    } while (i < changes.length && (changes[i].start < end || changes[i].start === start));
    if (start > at) parts.push(base.slice(at, start));
    left += start - at;
    right += start - at;
    const before = base.slice(start, end);
    const a = ours.slice(left, left + end - start + delta.local);
    const b = theirs.slice(right, right + end - start + delta.cloud);
    if (same(a, b)) parts.push(a);
    else {
      rows += a.length + b.length + before.length + 6;
      if (rows > 2000 || hunks.length === 200) return null;
      const suggested = same(before, a) ? 'cloud' : same(before, b) ? 'local' : null;
      const hunk = {before, local:a, cloud:b, left:left + 1, right:right + 1, suggested, choice:suggested};
      hunks.push(hunk);
      parts.push(hunk);
    }
    at = end;
    left += a.length;
    right += b.length;
  }
  parts.push(base.slice(at));
  for (const [index, part] of parts.entries()) {
    if (Array.isArray(part)) continue;
    part.leading = Array.isArray(parts[index - 1]) ? parts[index - 1].slice(-3) : [];
    part.trailing = Array.isArray(parts[index + 1]) ? parts[index + 1].slice(0,3) : [];
  }
  return {parts,hunks};
}

export function mergedText(plan) {
  return plan.parts.flatMap(part => {
    if (Array.isArray(part)) return part;
    if (part.choice === 'both') return [...part.local,...part.cloud];
    return part.choice === 'cloud' ? part.cloud : part.local;
  }).join('\n');
}
