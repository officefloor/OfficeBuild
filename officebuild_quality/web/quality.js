/*
 * Formats an application's front end, then checks its code.
 *
 * The rules are held here, never in the front end, so the code checked can not
 * change them, and comments turning a rule off are ignored. They change only
 * with a release of OfficeBuild.
 *
 *   node quality.js <folder>
 *
 * Writes a line for each file formatted, OFFICEBUILD_FORMATTED then the file,
 * and for each problem, OFFICEBUILD_PROBLEM then its file, line, rule and
 * message, apart by tabs. OFFICEBUILD_MORE gives how many more problems there
 * are than given. Exits 0 when there is no problem, 1 when there is, and 2 when
 * it could not check.
 */

import { existsSync } from 'node:fs';
import { glob, readFile, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';

import js from '@eslint/js';
import { ESLint } from 'eslint';
import reactHooks from 'eslint-plugin-react-hooks';
import * as prettier from 'prettier';
import tseslint from 'typescript-eslint';

/** Starts of the answer's lines. */
export const FORMATTED_LINE = 'OFFICEBUILD_FORMATTED ';
export const PROBLEM_LINE = 'OFFICEBUILD_PROBLEM ';
export const MORE_LINE = 'OFFICEBUILD_MORE ';

/** The front end's code, which is formatted and checked. */
export const FILES = ['src/**/*.{js,jsx,ts,tsx}', '*.config.{js,ts}'];

/** Not the front end's own code, or made by tools, such as TanStack Router's route tree. */
export const IGNORES = ['node_modules/**', 'dist/**', '**/*.gen.ts'];

/** How the code is formatted. */
export const FORMAT = { singleQuote: true, trailingComma: 'none', printWidth: 120 };

/** Most problems given, so the answer stays short. */
export const MOST_PROBLEMS = 40;

/** The rules. Each problem fails the check. */
export const RULES = tseslint.config(
  { ignores: IGNORES },
  {
    files: ['**/*.{js,jsx,ts,tsx}'],
    extends: [js.configs.recommended, ...tseslint.configs.recommended],
    plugins: { 'react-hooks': reactHooks },
    linterOptions: { noInlineConfig: true, reportUnusedDisableDirectives: 'off' },
    languageOptions: { ecmaVersion: 'latest', sourceType: 'module' },
    rules: {
      ...reactHooks.configs.recommended.rules,
      eqeqeq: 'error',
      'no-console': 'error',
      'no-debugger': 'error',
      'no-eval': 'error',
      'no-implied-eval': 'error',
      'no-new-func': 'error',
      // Security: what is shown is never run as code, as React escapes all else
      'no-script-url': 'error',
      'no-restricted-syntax': [
        'error',
        {
          selector: "JSXAttribute[name.name='dangerouslySetInnerHTML']",
          message: 'Show text, never HTML, so nothing a person enters is run as code in another person\'s page.'
        },
        {
          selector: "MemberExpression[property.name=/^(innerHTML|outerHTML)$/]",
          message: 'Set textContent, never HTML, so nothing a person enters is run as code in another person\'s page.'
        }
      ],
      'no-var': 'error',
      'prefer-const': 'error',
      // Type errors are fixed, never hidden
      '@typescript-eslint/ban-ts-comment': [
        'error',
        { 'ts-expect-error': true, 'ts-ignore': true, 'ts-nocheck': true, 'ts-check': false }
      ],
      '@typescript-eslint/no-explicit-any': 'error'
    }
  }
);

/**
 * Formats the front end's code, then checks it.
 *
 * @param {string} folder Front end's folder.
 * @returns {Promise<{ formatted: string[], problems: { file: string, line: number, rule: string, message: string }[] }>}
 */
export async function quality(folder) {
  // Formatted first, so no try is spent on spaces
  const formatted = [];
  for await (const file of glob(FILES, { cwd: folder, exclude: (path) => IGNORES.some((ignore) => matches(path, ignore)) })) {
    const path = join(folder, file);
    const code = await readFile(path, 'utf8');
    let made;
    try {
      made = await prettier.format(code, { ...FORMAT, filepath: path });
    } catch {
      // Not code that can be read, which checking finds
      continue;
    }
    if (made !== code) {
      await writeFile(path, made);
      formatted.push(file);
    }
  }

  const eslint = new ESLint({
    cwd: folder,
    overrideConfigFile: true,
    overrideConfig: RULES,
    errorOnUnmatchedPattern: false,
    cache: false
  });
  const problems = [];
  for (const result of await eslint.lintFiles(FILES)) {
    for (const message of result.messages) {
      if (message.severity === 2 || message.fatal) {
        problems.push({
          file: result.filePath.substring(folder.length + 1),
          line: message.line ?? 0,
          rule: message.ruleId ?? 'parse',
          message: message.message
        });
      }
    }
  }
  return { formatted: formatted.sort(), problems };
}

/**
 * Whether a path, relative to the folder, is under an ignored glob's folder or matches it.
 */
function matches(path, ignore) {
  if (ignore.endsWith('/**')) {
    const under = ignore.slice(0, -'/**'.length);
    return path === under || path.startsWith(`${under}/`);
  }
  if (ignore.startsWith('**/*')) {
    return path.endsWith(ignore.slice('**/*'.length));
  }
  return path === ignore;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const folder = process.argv[2] && resolve(process.argv[2]);
  if (!folder || !existsSync(folder)) {
    console.error("Name the front end's folder: node quality.js <folder>");
    process.exit(2);
  }
  try {
    const answer = await quality(folder);
    const lines = answer.formatted.map((file) => FORMATTED_LINE + file);
    const plain = (value) => String(value).replace(/\s+/g, ' ').trim();
    for (const problem of answer.problems.slice(0, MOST_PROBLEMS)) {
      lines.push(PROBLEM_LINE + [problem.file, problem.line, problem.rule, problem.message].map(plain).join('\t'));
    }
    if (answer.problems.length > MOST_PROBLEMS) {
      lines.push(MORE_LINE + (answer.problems.length - MOST_PROBLEMS));
    }
    lines.forEach((line) => console.log(line));
    process.exit(answer.problems.length === 0 ? 0 : 1);
  } catch (error) {
    console.error(`The front end could not be checked: ${error.message}`);
    process.exit(2);
  }
}
