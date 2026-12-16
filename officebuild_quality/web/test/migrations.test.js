import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { after, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { PROBLEM_LINE } from '../quality.js';
import { migrations } from '../migrations.js';

const COMMAND = join(resolve(dirname(fileURLToPath(import.meta.url)), '..'), 'migrations.js');

const folders = [];
after(() => folders.forEach((folder) => rmSync(folder, { recursive: true, force: true })));

/**
 * A folder of the migrations given.
 */
function folder(files) {
  const made = mkdtempSync(join(tmpdir(), 'officebuild-migrations-'));
  folders.push(made);
  for (const [file, sql] of Object.entries(files)) {
    writeFileSync(join(made, file), sql);
  }
  return made;
}

/**
 * The rules of the problems found.
 */
async function rules(files) {
  return (await migrations(folder(files))).problems.map((problem) => `${problem.file}:${problem.line} ${problem.rule}`);
}

test('passes migrations DSQL accepts, each one change', async () => {
  assert.deepEqual(
    await rules({
      'V1__item.sql': 'CREATE TABLE item (id UUID PRIMARY KEY DEFAULT gen_random_uuid(), name VARCHAR(100) NOT NULL);\n',
      'V2__item_note.sql': 'ALTER TABLE item ADD COLUMN note VARCHAR(200);\n',
      'V3__item_name_index.sql': 'CREATE INDEX ASYNC item_name ON item (name);\n',
      'V4__first_item.sql': "INSERT INTO item (name, note) VALUES ('first', 'kept');\n",
      'V5__item_note_default.sql': "ALTER TABLE item ALTER COLUMN note SET DEFAULT 'none';\n",
      'V6__item_note_removed.sql': 'ALTER TABLE item DROP COLUMN note;\n',
      'README.md': 'Not a migration, so not checked: CREATE INDEX item_size ON item (size);\n'
    }),
    []
  );
});

test('refuses an index not made with ASYNC', async () => {
  assert.deepEqual(await rules({ 'V1__index.sql': 'CREATE INDEX item_name ON item (name);\n' }), [
    'V1__index.sql:1 dsql-lint/index_async'
  ]);
});

test('refuses a column added with a default or not null, keeping its line', async () => {
  assert.deepEqual(
    await rules({ 'V1__colour.sql': "-- The item's colour\n\nALTER TABLE item ADD COLUMN colour VARCHAR(20) DEFAULT 'red';\n" }),
    ['V1__colour.sql:3 dsql-lint/add_column_constraint']
  );
  assert.deepEqual(await rules({ 'V1__weight.sql': 'ALTER TABLE item ADD COLUMN weight INTEGER NOT NULL;\n' }), [
    'V1__weight.sql:1 dsql-lint/add_column_constraint'
  ]);
});

test("refuses changing a column's type", async () => {
  assert.deepEqual(await rules({ 'V1__size.sql': 'ALTER TABLE item ALTER COLUMN size TYPE BIGINT;\n' }), [
    'V1__size.sql:1 dsql-lint/at_unsupported_alter_column_set_type'
  ]);
});

test('refuses more than one change to the schema in a migration, as Flyway runs each as one transaction', async () => {
  const found = await rules({
    'V1__two.sql': 'ALTER TABLE item ADD COLUMN a INTEGER;\nALTER TABLE item ADD COLUMN b INTEGER;\n'
  });
  assert.deepEqual(found.map((problem) => problem.split(' ')[1]), ['dsql-lint/multi_ddl_transaction']);
});

test('refuses a change to the schema with a change to data in a migration', async () => {
  const found = await rules({
    'V1__mixed.sql': "ALTER TABLE item ADD COLUMN c INTEGER;\nINSERT INTO item (name) VALUES ('x');\n"
  });
  assert.deepEqual(found.map((problem) => problem.split(' ')[1]), ['dsql-lint/mixed_ddl_dml_transaction']);
});

test('passes a migration of only changes to data, as DSQL applies them whole', async () => {
  assert.deepEqual(
    await rules({
      'V1__items.sql': "INSERT INTO item (name) VALUES ('first');\nINSERT INTO item (name) VALUES ('second');\n"
    }),
    []
  );
});

test('refuses a migration ending its transaction to hold another change, so each is one change', async () => {
  const found = await rules({
    'V1__two.sql': 'ALTER TABLE item ADD COLUMN a INTEGER;\nCOMMIT;\nBEGIN;\nALTER TABLE item ADD COLUMN b INTEGER;\n'
  });
  assert.ok(found.includes('V1__two.sql:2 officebuild/migration_transaction'), found.join('\n'));
  assert.ok(found.includes('V1__two.sql:3 officebuild/migration_transaction'), found.join('\n'));
  assert.deepEqual(
    await rules({ 'V1__end.sql': 'START TRANSACTION;\nALTER TABLE item ADD COLUMN a INTEGER;\nEND;\n' }).then((all) =>
      all.filter((each) => each.includes('officebuild/'))
    ),
    ['V1__end.sql:1 officebuild/migration_transaction', 'V1__end.sql:3 officebuild/migration_transaction']
  );
});

test('takes no word in a comment, quoted text or an expression as ending the transaction', async () => {
  assert.deepEqual(
    await rules({
      'V1__words.sql':
        "-- Commit to keeping each change alone\n/* BEGIN\nCOMMIT */\nINSERT INTO item (name, note) VALUES ('x', '\nCOMMIT;\n');\n",
      'V2__case.sql': "UPDATE item SET note = CASE WHEN name = 'x' THEN 'y'\n  END;\n"
    }).then((all) => all.filter((each) => each.includes('officebuild/'))),
    []
  );
});

test('refuses Flyway settings of its own, which could run a migration outside a transaction', async () => {
  assert.deepEqual(
    await rules({
      'V1__note.sql': 'ALTER TABLE item ADD COLUMN note VARCHAR(200);\n',
      'V1__note.sql.conf': 'executeInTransaction=false\n'
    }),
    ['V1__note.sql.conf:1 officebuild/migration_settings']
  );
});

test('refuses any kind of migration but a versioned one', async () => {
  assert.deepEqual(
    await rules({
      'R__items.sql': "INSERT INTO item (name) VALUES ('again');\n",
      'U2__undo.sql': 'ALTER TABLE item DROP COLUMN note;\n',
      'V2_one_underscore.sql': 'ALTER TABLE item ADD COLUMN size INTEGER;\n',
      'V3__item_size.sql': 'ALTER TABLE item ADD COLUMN amount INTEGER;\n',
      'V3.1__item_weight.sql': 'ALTER TABLE item ADD COLUMN weight INTEGER;\n'
    }),
    [
      'R__items.sql:1 officebuild/migration_kind',
      'U2__undo.sql:1 officebuild/migration_kind',
      'V2_one_underscore.sql:1 officebuild/migration_kind'
    ]
  );
});

test('gives each problem as a line, exiting 1', () => {
  const made = folder({ 'V1__index.sql': 'CREATE INDEX item_name ON item (name);\n' });
  const run = spawnSync(process.execPath, [COMMAND, made], { encoding: 'utf8' });
  assert.equal(run.status, 1);
  const lines = run.stdout.split('\n').filter((line) => line.startsWith(PROBLEM_LINE));
  assert.equal(lines.length, 1);
  const [file, line, rule, message] = lines[0].slice(PROBLEM_LINE.length).split('\t');
  assert.deepEqual([file, line, rule], ['V1__index.sql', '1', 'dsql-lint/index_async']);
  assert.match(message, /ASYNC/);
});

test('exits 0 with nothing to say for migrations DSQL accepts', () => {
  const made = folder({ 'V1__note.sql': 'ALTER TABLE item ADD COLUMN note VARCHAR(200);\n' });
  const run = spawnSync(process.execPath, [COMMAND, made], { encoding: 'utf8' });
  assert.equal(run.status, 0);
  assert.equal(run.stdout, '');
});

test('exits 2 without a folder', () => {
  const run = spawnSync(process.execPath, [COMMAND, join(tmpdir(), 'officebuild-no-such-folder')], { encoding: 'utf8' });
  assert.equal(run.status, 2);
});
