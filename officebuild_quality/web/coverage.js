/*
 * Works out which lines of a front end's code its tests ran.
 *
 * The template's Playwright fixture writes what each page ran, as Chromium
 * measures it of the built files, into the coverage folder, one file
 * frontend-*.json each. The build's source maps lead back to the lines of the
 * front end's own code.
 *
 *   node coverage.js <front end folder> <coverage folder>
 *
 * Writes a line for each file of the front end's own code that was built,
 * OFFICEBUILD_LINES then the file, the lines run, and the lines not run, apart
 * by tabs, each list of lines apart by commas. A line holding no code, which
 * the build's source map does not lead to, is in neither. Exits 0, or 2 when it
 * could not work it out.
 */

import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { join, relative, resolve, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

import { TraceMap, eachMapping } from '@jridgewell/trace-mapping';
import v8ToIstanbul from 'v8-to-istanbul';

/** Start of each answer line. */
export const LINES_LINE = 'OFFICEBUILD_LINES ';

/** Files the fixture writes. */
export const MEASURE_FILE = /^frontend-.*\.json$/;

/** The front end's own code, as quality.js checks. */
const OWN_CODE = /^src\/.*\.(js|jsx|ts|tsx)$/;

/** Code made by tools. */
const MADE = /\.gen\.ts$/;

/**
 * Works out which lines the tests ran.
 *
 * @param {string} folder Front end's folder, holding its built files in dist.
 * @param {string} measures Coverage folder.
 * @returns {Promise<Map<string, Map<number, boolean>>>} For each file, relative to the
 *          front end's folder, whether each line holding code was run.
 */
export async function coverage(folder, measures) {
  const dist = resolve(folder, 'dist');
  const lines = new Map();
  const own = (path) => {
    const file = relative(folder, withoutQuery(path)).split(sep).join('/');
    return OWN_CODE.test(file) && !MADE.test(file) ? file : null;
  };

  // Every line holding code, as not run, so code no page loaded is counted
  for (const mapFile of mapFiles(dist)) {
    for (const [source, held] of codeLines(JSON.parse(readFileSync(mapFile, 'utf8')), mapFile)) {
      const file = own(source);
      if (file) {
        const ran = lines.get(file) ?? new Map();
        held.forEach((line) => ran.set(line, ran.get(line) ?? false));
        lines.set(file, ran);
      }
    }
  }
  if (!existsSync(measures)) {
    return lines;
  }
  for (const name of readdirSync(measures).filter((file) => MEASURE_FILE.test(file)).sort()) {
    const entries = JSON.parse(readFileSync(join(measures, name), 'utf8'));
    for (const entry of Array.isArray(entries) ? entries : []) {
      const built = builtFile(dist, entry.url);
      if (!built || !existsSync(`${built}.map`) || typeof entry.source !== 'string') {
        continue;
      }
      const map = JSON.parse(readFileSync(`${built}.map`, 'utf8'));
      const code = codeLines(map, `${built}.map`);
      const converter = v8ToIstanbul(built, 0, { source: entry.source, sourceMap: { sourcemap: map } });
      await converter.load();
      converter.applyCoverage(entry.functions ?? []);
      for (const [path, file] of Object.entries(converter.toIstanbul())) {
        const ownFile = own(path);
        if (!ownFile) {
          continue;
        }
        const ran = lines.get(ownFile) ?? new Map();
        const holdsCode = code.get(resolve(withoutQuery(path))) ?? new Set();
        for (const [id, location] of Object.entries(file.statementMap)) {
          const line = location.start.line;
          if (holdsCode.has(line)) {
            ran.set(line, (ran.get(line) ?? false) || file.s[id] > 0);
          }
        }
        lines.set(ownFile, ran);
      }
    }
  }
  return lines;
}

/**
 * A source's file, without what a tool added after it, such as TanStack
 * Router's ?tsr-split=component for the part of a page split from it.
 */
function withoutQuery(path) {
  return path.replace(/[?#].*$/, '');
}

/**
 * The source maps of the built files.
 */
function mapFiles(dist) {
  if (!existsSync(dist)) {
    return [];
  }
  return readdirSync(dist, { recursive: true })
    .map((file) => join(dist, String(file)))
    .filter((file) => file.endsWith('.js.map'))
    .sort();
}

/**
 * The lines of each source holding code, being those the source map leads to.
 */
function codeLines(map, mapFile) {
  const lines = new Map();
  eachMapping(new TraceMap(map, pathToFileURL(mapFile).href), (mapping) => {
    if (mapping.source && mapping.originalLine) {
      const source = withoutQuery(
        mapping.source.startsWith('file:') ? fileURLToPath(mapping.source) : resolve(mapping.source)
      );
      const held = lines.get(source) ?? new Set();
      held.add(mapping.originalLine);
      lines.set(source, held);
    }
  });
  return lines;
}

/**
 * The built file a page loaded, by the path of its address, only within dist.
 */
function builtFile(dist, url) {
  let path;
  try {
    path = decodeURIComponent(new URL(url).pathname);
  } catch {
    return null;
  }
  const file = resolve(dist, `.${path}`);
  return file.startsWith(dist + sep) && file.endsWith('.js') ? file : null;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const [folder, measures] = process.argv.slice(2).map((path) => path && resolve(path));
  if (!folder || !measures || !existsSync(folder)) {
    console.error("Name the front end's folder and the coverage folder: node coverage.js <folder> <coverage>");
    process.exit(2);
  }
  try {
    const measured = await coverage(folder, measures);
    for (const file of [...measured.keys()].sort()) {
      const ran = [];
      const notRan = [];
      for (const [line, isRan] of [...measured.get(file)].sort((a, b) => a[0] - b[0])) {
        (isRan ? ran : notRan).push(line);
      }
      console.log(`${LINES_LINE}${file}\t${ran.join(',')}\t${notRan.join(',')}`);
    }
  } catch (error) {
    console.error(`What the front end's tests ran could not be worked out: ${error.message}`);
    process.exit(2);
  }
}
