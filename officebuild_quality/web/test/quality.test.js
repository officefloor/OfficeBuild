import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { after, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { FORMATTED_LINE, MORE_LINE, MOST_PROBLEMS, PROBLEM_LINE, quality } from '../quality.js';

const COMMAND = join(resolve(dirname(fileURLToPath(import.meta.url)), '..'), 'quality.js');

const folders = [];
after(() => folders.forEach((folder) => rmSync(folder, { recursive: true, force: true })));

/**
 * A front end holding the files given.
 */
function frontEnd(files) {
  const folder = mkdtempSync(join(tmpdir(), 'officebuild-quality-'));
  folders.push(folder);
  for (const [path, content] of Object.entries(files)) {
    mkdirSync(dirname(join(folder, path)), { recursive: true });
    writeFileSync(join(folder, path), content);
  }
  return folder;
}

const CLEAN = `import { useState } from 'react';

export function Counter() {
  const [count, setCount] = useState(0);
  return <button onClick={() => setCount(count + 1)}>{count}</button>;
}
`;

test('passes clean code, leaving it as it is', async () => {
  const folder = frontEnd({ 'src/Counter.tsx': CLEAN });
  assert.deepEqual(await quality(folder), { formatted: [], problems: [] });
  assert.equal(readFileSync(join(folder, 'src/Counter.tsx'), 'utf8'), CLEAN);
});

test('formats the code, so no try is spent on spaces', async () => {
  const folder = frontEnd({
    'src/Counter.tsx': CLEAN.replaceAll("'", '"').replaceAll(';', ''),
    'vite.config.ts': 'export default {plugins: []}\n'
  });
  assert.deepEqual(await quality(folder), { formatted: ['src/Counter.tsx', 'vite.config.ts'], problems: [] });
  assert.equal(readFileSync(join(folder, 'src/Counter.tsx'), 'utf8'), CLEAN);
  assert.equal(readFileSync(join(folder, 'vite.config.ts'), 'utf8'), 'export default { plugins: [] };\n');
});

test('finds each problem, with its file, line and rule', async () => {
  const folder = frontEnd({
    'src/api.ts': `export function same(a: any) {\n  var b = a == 1;\n  return b;\n}\n`
  });
  const answer = await quality(folder);
  assert.deepEqual(
    answer.problems.map((problem) => `${problem.file}:${problem.line} ${problem.rule}`),
    ['src/api.ts:1 @typescript-eslint/no-explicit-any', 'src/api.ts:2 no-var', 'src/api.ts:2 eqeqeq']
  );
  assert.ok(answer.problems.every((problem) => problem.message));
});

test('holds to the rules, whatever the code says', async () => {
  const folder = frontEnd({
    'eslint.config.js': 'export default [];\n',
    'src/quiet.ts': `/* eslint-disable */\n// @ts-expect-error\nexport const x: number = 'x';\nconsole.log(x); // eslint-disable-line\n`
  });
  const rules = (await quality(folder)).problems.map((problem) => problem.rule);
  assert.deepEqual(rules, ['@typescript-eslint/ban-ts-comment', 'no-console']);
});

test('checks the rules of hooks', async () => {
  const folder = frontEnd({
    'src/Counter.tsx': `import { useState } from 'react';\n\nexport function Counter({ shown }: { shown: boolean }) {\n  if (shown) {\n    useState(0);\n  }\n  return null;\n}\n`
  });
  assert.deepEqual((await quality(folder)).problems.map((problem) => problem.rule), ['react-hooks/rules-of-hooks']);
});

test('never shows what is entered as code', async () => {
  const folder = frontEnd({
    'src/Note.tsx': `export function Note({ text }: { text: string }) {\n  return <div dangerouslySetInnerHTML={{ __html: text }} />;\n}\n`,
    'src/show.ts': `export function show(element: HTMLElement, text: string) {\n  element.innerHTML = text;\n}\n`,
    'src/Link.tsx': `export function Link() {\n  return <a href={'javascript:void(0)'}>Go</a>;\n}\n`
  });
  assert.deepEqual(
    (await quality(folder)).problems.map((problem) => `${problem.file}:${problem.line} ${problem.rule}`),
    ['src/Link.tsx:2 no-script-url', 'src/Note.tsx:2 no-restricted-syntax', 'src/show.ts:2 no-restricted-syntax']
  );
});

test('leaves what is not the front end own code', async () => {
  const messy = 'var  a = 1\n';
  const folder = frontEnd({
    'src/routeTree.gen.ts': messy,
    'dist/index.js': messy,
    'node_modules/package/index.ts': messy,
    'tests/home.spec.ts': messy
  });
  assert.deepEqual(await quality(folder), { formatted: [], problems: [] });
  assert.equal(readFileSync(join(folder, 'src/routeTree.gen.ts'), 'utf8'), messy);
});

test('code that can not be read is a problem', async () => {
  const folder = frontEnd({ 'src/broken.ts': 'export const = ;\n' });
  const answer = await quality(folder);
  assert.deepEqual(answer.formatted, []);
  assert.deepEqual(
    answer.problems.map((problem) => `${problem.file}:${problem.line} ${problem.rule}`),
    ['src/broken.ts:1 parse']
  );
});

test('answers in one line, with the most problems given', () => {
  const code = Array.from({ length: MOST_PROBLEMS + 2 }, (_, index) => `export var a${index} = 1;`).join('\n');
  const folder = frontEnd({ 'src/many.ts': `${code}\n` });
  const run = spawnSync(process.execPath, [COMMAND, folder], { encoding: 'utf8' });
  assert.equal(run.status, 1, run.stderr);
  const lines = run.stdout.split('\n');
  const problems = lines.filter((line) => line.startsWith(PROBLEM_LINE));
  assert.equal(problems.length, MOST_PROBLEMS);
  assert.deepEqual(problems[0].substring(PROBLEM_LINE.length).split('\t'), [
    'src/many.ts',
    '1',
    'no-var',
    'Unexpected var, use let or const instead.'
  ]);
  assert.deepEqual(lines.filter((line) => line.startsWith(MORE_LINE)), [`${MORE_LINE}2`]);
  assert.deepEqual(lines.filter((line) => line.startsWith(FORMATTED_LINE)), []);

  const clean = spawnSync(process.execPath, [COMMAND, frontEnd({ 'src/Counter.tsx': CLEAN })], { encoding: 'utf8' });
  assert.equal(clean.status, 0, clean.stderr);
  assert.equal(spawnSync(process.execPath, [COMMAND], { encoding: 'utf8' }).status, 2, 'No folder');
  assert.equal(spawnSync(process.execPath, [COMMAND, folder + '-none'], { encoding: 'utf8' }).status, 2);
});
