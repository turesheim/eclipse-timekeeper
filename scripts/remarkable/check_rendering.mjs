// Show rmctl's own pixels and glyph outlines as images. No HTML from the notebooks enters the DOM.
import assert from 'node:assert/strict';
import { mkdir, readFile, readdir } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { join } from 'node:path';

const { chromium } = createRequire(new URL('../../server/web/package.json', import.meta.url))('@playwright/test');
const root = process.argv[2];
const views = join(root, 'views');
const viewport = { width: 702, height: 936 };
const tasks = { 'trail-1': '01'.repeat(13), 'checklist-1': '010', 'checked-1': '110' };

// Read the marker column in the half-scale render, independently of the Markdown and v6 parser.
// The squares are about 14 px wide. Ignore bullet dots, glyphs and antialiasing at the edges.
function taskBoxes() {
  const image = document.images[0];
  const canvas = document.createElement('canvas');
  canvas.width = 20;
  canvas.height = image.height;
  const ctx = canvas.getContext('2d');
  ctx.fillStyle = 'white';
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.drawImage(image, -119, 0, image.width, image.height);
  const pixels = ctx.getImageData(0, 0, canvas.width, canvas.height).data;
  const boxes = [];
  let band = [];
  for (let y = 0; y < canvas.height; y++) {
    let dark = 0;
    for (let x = 0; x < canvas.width; x++) if (pixels[4 * (y * canvas.width + x)] < 160) dark++;
    if (dark) {
      band.push(dark);
      continue;
    }
    if (band.length >= 12 && band.length <= 16
        && Math.max(...band.slice(0, 2)) >= 12 && Math.max(...band.slice(-2)) >= 12) {
      boxes.push({ top: y - band.length, checked: band[Math.floor(band.length / 2)] > 7 });
    }
    band = [];
  }
  return boxes;
}

async function capture(page, file) {
  const data = await readFile(join(root, file));
  const type = file.endsWith('.png') ? 'png' : 'svg+xml';
  const name = file.slice(0, -4);
  await page.setContent('<style>body{margin:0}img{display:block;width:100%}</style><img>');
  const height = await page.evaluate(async src => {
    const image = document.images[0];
    image.src = src;
    await image.decode();
    return image.height;
  }, 'data:image/' + type + ';base64,' + data.toString('base64'));
  const last = Math.max(0, height - viewport.height);
  let middle = Math.round(last / 2);
  if (tasks[name]) {
    const boxes = await page.evaluate(taskBoxes);
    assert.equal(boxes.map(box => Number(box.checked)).join(''), tasks[name], name + ' checkbox states changed');
    if (name === 'trail-1') {
      assert(height > 16 * viewport.height, 'Scrolling text cut short');
      middle = boxes[12].top - 200; // Include the Trail 07 heading and the first two tasks.
    }
  }
  const positions = last > viewport.height
    ? [['-start', 0], ['-middle', middle], ['-end', last]]
    : [['', 0]];
  for (const [part, top] of positions) {
    const rows = await page.evaluate(y => {
      window.scrollTo(0, y);
      const canvas = document.createElement('canvas');
      canvas.width = innerWidth;
      canvas.height = innerHeight;
      const ctx = canvas.getContext('2d');
      const image = document.images[0];
      ctx.fillStyle = 'white';
      ctx.fillRect(0, 0, innerWidth, innerHeight);
      ctx.drawImage(image, 0, -scrollY, image.width, image.height);
      const { data } = ctx.getImageData(0, 0, innerWidth, innerHeight);
      let visible = 0;
      for (let y = 0; y < innerHeight; y++) {
        for (let x = 0; x < innerWidth; x++) {
          const i = (y * innerWidth + x) * 4;
          if (Math.min(data[i], data[i + 1], data[i + 2]) < 190) {
            visible++;
            break;
          }
        }
      }
      return visible;
    }, top);
    assert(rows > (name === 'trail-1' ? 120 : 8), name + part + ' looks empty');
    await page.screenshot({path: join(views, name + part + '.png'), fullPage: !part});
  }
}

async function compare(first, second, changed) {
  const [a, b] = await Promise.all([first, second].map(name => readFile(join(views, name + '.png'))));
  assert.equal(!a.equals(b), changed, first + ' and ' + second + (changed ? ' look identical' : ' differ'));
}

assert(process.versions.node.startsWith('24.'), 'Use Node 24');
await mkdir(views);
const browser = await chromium.launch();
try {
  const page = await browser.newPage({ offline: true, viewport });
  for (const file of (await readdir(root)).sort()) {
    if (/^[a-z0-9-]+-\d+\.(svg|png)$/.test(file)) await capture(page, file);
  }
  for (const i of [1, 2, 3]) await compare('checklist-' + i, 'checked-' + i, i === 1);
  for (const i of [2, 4]) await compare('diagrams-' + i, 'diagrams-' + (i + 1), false);
  for (const i of [1, 2, 3, 4, 5]) await compare('diagrams-' + i, 'diagrams-marked-' + i, i === 3 || i === 5);
  console.log('PASS three scrolling views, 26 tasks, a changed checkmark, unchanged pictures and ink on the second copies only');
} finally {
  await browser.close();
}
