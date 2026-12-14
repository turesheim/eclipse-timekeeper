import {highlightColor,highlightForeground} from '../src/markdown-highlight.js';
import {test} from 'node:test';
import assert from 'node:assert/strict';
import {unified} from 'unified';
import remarkParse from 'remark-parse';
import remarkStringify from 'remark-stringify';
import remarkGfm from 'remark-gfm';
import {remarkInlineStyles} from '../editor/remark-inline-styles.js';
import {normalizeFormatting} from '../editor/redundant-formatting.js';

const parser=()=>unified().use(remarkParse).use(remarkGfm,{singleTilde:false}).use(remarkInlineStyles).use(remarkStringify);
const marks=node=>[...(['highlight','subscript','superscript','delete'].includes(node.type)?[node.type]:[]),...(node.children||[]).flatMap(marks)];
test('highlight, subscript and superscript parse alongside nested Markdown and double-tilde strike',()=>{
  const p=parser(),source='==very **important** words==, H~2~O, X^2^ and ~~obsolete~~.\n';
  const tree=p.runSync(p.parse(source));assert.deepEqual(marks(tree),['highlight','subscript','superscript','delete']);
  const saved=p.stringify(tree);assert.ok(saved.includes('==very **important** words=='));assert.ok(saved.includes('H~2~O'));assert.ok(saved.includes('X^2^'));
  assert.deepEqual(marks(p.runSync(p.parse(saved))),marks(tree));
});
test('code, escaped delimiters, incomplete forms and URL destinations remain literal',()=>{
  const p=parser();
  for(const source of ['`==a== ~2~ ^2^`','```md\n==a== ~2~ ^2^\n```','\\==a== \\~2~ \\^2^','==unfinished','~two words~','^two words^','[link](https://example.org/==a==/~2~/^2^)']){
    const tree=p.runSync(p.parse(source));assert.deepEqual(marks(tree),[],source);assert.deepEqual(marks(p.runSync(p.parse(p.stringify(tree)))),[],source);
  }
});
test('highlight admits nested inline styles and literal equals or code delimiters',()=>{
  const p=parser();
  for(const source of ['==a = b==','==a `x==y` z==','==**bold** and ~2~ and ^3^==','==x\\==y==']){
    const tree=p.runSync(p.parse(source));assert.equal(tree.children[0].children[0].type,'highlight',source);
    assert.deepEqual(marks(p.runSync(p.parse(p.stringify(tree)))),marks(tree),source);
  }
});

test('redundant nested bold retains the complete outer span without mutating source nodes',()=>{
  const p=parser(),tree=p.runSync(p.parse('**Wait before activating **ControllerConfig**.**\n')),before=structuredClone(tree);
  const normalized=normalizeFormatting(tree),strong=normalized.children[0].children[0];
  assert.equal(strong.type,'strong');assert.deepEqual(strong.children.map(node=>[node.type,node.value]),[['text','Wait before activating ControllerConfig.']]);
  assert.equal(p.stringify(normalized),'**Wait before activating ControllerConfig.**\n');assert.deepEqual(tree,before);
});

test('different nested marks and link destinations retain their meaning',()=>{
  const p=parser(),source='**Outer *emphasis* and [**linked**](https://example.invalid/a "Title") tail.**\n';
  const normalized=normalizeFormatting(p.runSync(p.parse(source))),outer=normalized.children[0].children[0];
  assert.equal(outer.type,'strong');assert.equal(outer.children[1].type,'emphasis');
  const link=outer.children.find(node=>node.type==='link');assert.equal(link.url,'https://example.invalid/a');assert.equal(link.title,'Title');assert.equal(link.children[0].value,'linked');
  assert.equal(outer.children.at(-1).value,' tail.');
});

test('highlight prefixes preserve authored colors and nested phrasing through serialization',()=>{
  const p=parser();
  for(const color of ['PlUm','#90EE9080','rgb(144 238 144 / 50%)','hsl(120, 73%, 75%)','oklch(80% .1 120)','red;display:none','var(--private)','']){
    const source='=={'+color+'}**bold** *italic* [link](https://example.org) ~~old~~==\n';
    const tree=p.runSync(p.parse(source)),mark=tree.children[0].children[0];
    assert.equal(mark.color,color);
    assert.deepEqual(mark.children.filter(node=>node.type!=='text').map(node=>node.type),['strong','emphasis','link','delete']);
    assert.equal(p.stringify(tree),source);
  }
});

test('missing highlight braces, literal code and escaped openings keep their text',()=>{
  const p=parser();
  for(const source of ['=={bad color==','=={red}==','`=={blue}code==`','\\=={red}escaped==','```\n=={red}code==\n```']){
    const tree=p.runSync(p.parse(source)),node=tree.children[0].children?.[0]||tree.children[0];
    assert.equal(node.color,undefined);
    assert.ok((node.value??node.children[0].value).includes('{'));
    assert.deepEqual(marks(p.parse(p.stringify(tree))),marks(tree));
  }
});

test('partially recolored highlights round-trip as adjacent runs',()=>{
  const p=parser(),source='=={red}a===={blue}b====c==\n';
  const tree=p.parse(source);
  assert.deepEqual(tree.children[0].children.map(node=>[node.color,node.children[0].value]),[['red','a'],['blue','b'],[undefined,'c']]);
  assert.equal(p.stringify(tree),source);
});

test('highlight contrast chooses the higher contrast ink around the WCAG crossover',()=>{
  for(const [rgb,expected] of [[[117,117,117],'white'],[[118,118,118],'black'],[[28,48,41],'white'],[[221,160,221],'black']]){
    assert.equal(highlightForeground(rgb),expected);
  }
});

test('declarations, markup and context-dependent values are rejected before painting',()=>{
  for(const value of ['red;display:none','red!important','red/* comment */','currentColor','var(--theme)','inherit','light-dark(white,black)','url("x");color:red','<img src=x onerror=alert(1)>']){
    assert.equal(highlightColor(value),null);
  }
});
