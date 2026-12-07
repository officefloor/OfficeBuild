import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { after, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import ts from 'typescript';

import { LINES_LINE, coverage } from '../coverage.js';

const COMMAND = join(resolve(dirname(fileURLToPath(import.meta.url)), '..'), 'coverage.js');

const folders = [];
after(() => folders.forEach((folder) => rmSync(folder, { recursive: true, force: true })));

const SOURCE = `// Prices of the cakes
export function price(size: string): number {
  if (size === 'large') {
    return 30;
  }
  return 20;
}

price('small');
`;

/**
 * A front end whose source is built, with its source map, as Vite builds it,
 * then run as a page would run it, measured as Chromium measures it.
 */
function measuredFrontEnd(source = SOURCE, sourceName = '../../src/price.ts') {
  const folder = mkdtempSync(join(tmpdir(), 'officebuild-coverage-'));
  folders.push(folder);
  mkdirSync(join(folder, 'src'));
  writeFileSync(join(folder, 'src', 'price.ts'), source);
  const built = ts.transpileModule(source, {
    fileName: 'price.ts',
    // Comments left out, as Vite's build leaves them out
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022, sourceMap: true, removeComments: true }
  });
  const assets = join(folder, 'dist', 'assets');
  mkdirSync(assets, { recursive: true });
  const map = JSON.parse(built.sourceMapText);
  // With the code, as Vite's source maps carry it
  map.sources = [sourceName];
  map.sourcesContent = [source];
  const code = built.outputText.replace(/\/\/# sourceMappingURL=.*$/m, '');
  writeFileSync(join(assets, 'index.js'), code);
  writeFileSync(join(assets, 'index.js.map'), JSON.stringify(map));

  // Run, measured by V8 as Chromium measures a page
  const v8 = join(folder, 'v8');
  const run = spawnSync(process.execPath, [join(assets, 'index.js')], { env: { ...process.env, NODE_V8_COVERAGE: v8 } });
  assert.equal(run.status, 0, run.stderr.toString());
  const measured = readdirSync(v8).flatMap((file) => JSON.parse(readFileSync(join(v8, file), 'utf8')).result);
  const script = measured.find((entry) => entry.url === pathToFileURL(join(assets, 'index.js')).href);
  const measures = join(folder, 'coverage');
  mkdirSync(measures);
  writeFileSync(
    join(measures, 'frontend-1.json'),
    JSON.stringify([
      { url: 'https://localhost:8443/assets/index.js', source: code, functions: script.functions },
      { url: 'https://localhost:8443/assets/vendor.js', source: 'x', functions: [] },
      { url: 'https://localhost:8443/../outside.js', source: 'x', functions: [] }
    ])
  );
  return { folder, measures };
}

test('finds the lines the tests ran, and those they did not', async () => {
  const { folder, measures } = measuredFrontEnd();
  const lines = await coverage(folder, measures);
  assert.deepEqual([...lines.keys()], ['src/price.ts']);
  const ran = lines.get("src/price.ts");
  assert.equal(ran.get(3), true, 'The test of the size');
  assert.equal(ran.get(4), false, 'The large price, never asked');
  assert.equal(ran.get(6), true, 'The small price');
  assert.equal(ran.has(1), false, 'A comment holds no code');
  assert.equal(ran.has(8), false, 'Nor does a blank line');
});

test('a part of a page split from it is the page', async () => {
  const { folder, measures } = measuredFrontEnd(SOURCE, '../../src/price.ts?tsr-split=component');
  const lines = await coverage(folder, measures);
  assert.deepEqual([...lines.keys()], ['src/price.ts']);
  assert.equal(lines.get('src/price.ts').get(3), true);
  assert.equal(lines.get('src/price.ts').get(4), false);
});

test('code no page loaded is not run', async () => {
  const { folder } = measuredFrontEnd();
  const lines = await coverage(folder, join(folder, 'none'));
  assert.deepEqual([...lines.keys()], ['src/price.ts']);
  assert.ok([...lines.get('src/price.ts').values()].every((ran) => !ran));
  assert.equal(lines.get('src/price.ts').has(1), false, 'A comment holds no code');
});

test('nothing built, nothing found', async () => {
  const folder = mkdtempSync(join(tmpdir(), 'officebuild-coverage-'));
  folders.push(folder);
  assert.deepEqual(await coverage(folder, join(folder, 'none')), new Map());
});

test('answers a line for each file', () => {
  const { folder, measures } = measuredFrontEnd();
  const run = spawnSync(process.execPath, [COMMAND, folder, measures], { encoding: 'utf8' });
  assert.equal(run.status, 0, run.stderr);
  const lines = run.stdout.split('\n').filter((line) => line.startsWith(LINES_LINE));
  assert.equal(lines.length, 1);
  const [file, ran, notRan] = lines[0].substring(LINES_LINE.length).split('\t');
  assert.equal(file, 'src/price.ts');
  assert.ok(ran.split(',').includes('3'), ran);
  assert.ok(notRan.split(',').includes('4'), notRan);
  assert.equal(spawnSync(process.execPath, [COMMAND], { encoding: 'utf8' }).status, 2);
});
