/*
 * Checks an application's database migrations hold only what Aurora DSQL
 * accepts, with AWS's dsql-lint, as the PostgreSQL standing in for DSQL locally
 * accepts more.
 *
 *   node migrations.js <folder>
 *
 * Flyway runs each migration as one transaction, so each is given to dsql-lint
 * inside BEGIN and COMMIT, on its first and last line, so its lines keep their
 * numbers. dsql-lint then also refuses a migration with more than one change to
 * the schema, or a change to the schema with a change to data, as DSQL does.
 *
 * So each migration is one change, applied whole or not at all, with one version
 * and one checksum in Flyway's history. Its own rules keep it so: a migration
 * may not start or end a transaction itself, have Flyway settings of its own,
 * which could run it outside a transaction, or be any kind but a versioned one,
 * V<number>__<what>.sql, as a repeatable one runs again whenever it changes.
 *
 * Writes the same lines as quality.js: for each problem, OFFICEBUILD_PROBLEM
 * then its file, line, rule and message, apart by tabs, and OFFICEBUILD_MORE
 * how many more problems there are than given. Exits 0 when there is no
 * problem, 1 when there is, and 2 when it could not check.
 */

import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { readdir, readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { join, resolve } from 'node:path';

import { MORE_LINE, MOST_PROBLEMS, PROBLEM_LINE } from './quality.js';

/** dsql-lint, which runs its native build for this system. */
const DSQL_LINT = createRequire(import.meta.url).resolve('@aws/dsql-lint/bin/dsql-lint');

/** dsql-lint's exit when it found problems. */
const FOUND = 1;

/** A versioned migration, the only kind allowed. */
const VERSIONED = /^V[0-9]+(\.[0-9]+)*__[^.].*\.sql$/;

/** A statement starting or ending a transaction. */
const TRANSACTION =
  /^((BEGIN|COMMIT|ROLLBACK|START\s+TRANSACTION|SAVEPOINT|PREPARE\s+TRANSACTION)\b|(END|ABORT)(\s+(TRANSACTION|WORK))?\s*$)/i;

/**
 * Checks the migrations in the folder.
 *
 * @param {string} folder Folder of the migrations, each a .sql file.
 * @returns {Promise<{problems: {file: string, line: number, rule: string, message: string}[]}>}
 */
export async function migrations(folder) {
  const all = (await readdir(folder)).sort();
  const problems = [];
  for (const file of all.filter((each) => each.endsWith('.sql.conf'))) {
    problems.push({
      file,
      line: 1,
      rule: 'officebuild/migration_settings',
      message: 'A migration may not have Flyway settings of its own, as they could run it outside a transaction. Remove this file.'
    });
  }
  const files = all.filter((file) => file.endsWith('.sql'));
  for (const file of files) {
    if (!VERSIONED.test(file)) {
      problems.push({
        file,
        line: 1,
        rule: 'officebuild/migration_kind',
        message:
          'Only a versioned migration is allowed, named V<number>__<what>.sql, such as V3__item_size.sql, so it runs once with one checksum.'
      });
    }
    const sql = await readFile(join(folder, file), 'utf8');
    for (const statement of statements(sql)) {
      if (TRANSACTION.test(statement.text)) {
        problems.push({
          file,
          line: statement.line,
          rule: 'officebuild/migration_transaction',
          message:
            'A migration may not start or end a transaction, as Flyway runs each as one. Put each change in a migration of its own.'
        });
      }
    }
    const lint = spawnSync(process.execPath, [DSQL_LINT, '--format', 'json', '-'], {
      input: `BEGIN; ${sql}\nCOMMIT;\n`,
      encoding: 'utf8'
    });
    if ((lint.status !== 0) && (lint.status !== FOUND)) {
      throw new Error(`dsql-lint could not check ${file}: ${(lint.stderr || lint.stdout || '').trim()}`);
    }
    const answer = JSON.parse(lint.stdout);
    for (const each of answer.files) {
      if (each.error) {
        throw new Error(`dsql-lint could not check ${file}: ${each.error}`);
      }
      for (const diagnostic of each.diagnostics) {
        const message = diagnostic.suggestion
          ? `${diagnostic.message} ${diagnostic.suggestion}`
          : diagnostic.message;
        problems.push({ file, line: diagnostic.line, rule: `dsql-lint/${diagnostic.rule}`, message });
      }
    }
  }
  return { problems };
}

/**
 * The SQL with its comments and quoted text blanked, keeping each line, so a
 * word in them is not taken as a statement.
 *
 * @param {string} sql SQL.
 * @returns {string} SQL with comments and quoted text as spaces.
 */
export function withoutComments(sql) {
  return sql.replace(/--[^\n]*|\/\*[\s\S]*?\*\/|'(?:[^']|'')*'|"(?:[^"]|"")*"|\$\$[\s\S]*?\$\$/g, (match) =>
    match.replace(/[^\n]/g, ' ')
  );
}

/**
 * The statements of the SQL, apart by semicolons outside comments and quoted
 * text, each with the line it starts on.
 *
 * @param {string} sql SQL.
 * @returns {{text: string, line: number}[]} Each statement, without its comments.
 */
export function statements(sql) {
  const found = [];
  let line = 1;
  for (const part of withoutComments(sql).split(';')) {
    const leading = part.match(/^\s*/)[0];
    const text = part.trim();
    if (text) {
      found.push({ text, line: line + (leading.match(/\n/g) || []).length });
    }
    line += (part.match(/\n/g) || []).length;
  }
  return found;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const folder = process.argv[2] && resolve(process.argv[2]);
  if (!folder || !existsSync(folder)) {
    console.error("Name the migrations' folder: node migrations.js <folder>");
    process.exit(2);
  }
  try {
    const answer = await migrations(folder);
    const plain = (value) => String(value).replace(/\s+/g, ' ').trim();
    const lines = [];
    for (const problem of answer.problems.slice(0, MOST_PROBLEMS)) {
      lines.push(PROBLEM_LINE + [problem.file, problem.line, problem.rule, problem.message].map(plain).join('\t'));
    }
    if (answer.problems.length > MOST_PROBLEMS) {
      lines.push(MORE_LINE + (answer.problems.length - MOST_PROBLEMS));
    }
    lines.forEach((line) => console.log(line));
    process.exit(answer.problems.length === 0 ? 0 : 1);
  } catch (error) {
    console.error(`The migrations could not be checked: ${error.message}`);
    process.exit(2);
  }
}
