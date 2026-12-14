# v0.3.0 (in progress, branch `next`)

Phase 1: rules derived from the catalog.

- **`rules` command:** per column, hashed or excluded and the rule that decided it (name rule, catalog, rules
  file), foreign keys marked. `--format registry` exports the effective rules as YAML, `--check` lists the
  integer id columns that only the name rules exclude. `churn-columns` is a deprecated alias of
  `rules --format pipe`.
- **Catalog layer, opt-in (`--catalog`):** identity columns and `nextval()` defaults are generated surrogates
  and are excluded, and single-column foreign keys count as references. Off by default, so default flags give
  0.2's results on any database; on ZFIN it changes nothing either way (all 566 tables have the same excluded
  columns). `rules --check` turns it on itself. `--references content` without `--catalog` counts only
  declared `references:`; `zfin.yaml` now declares `ptfs_psg_id`.
- **`rules.tsv`** in every snapshot: the role and source of every column; `registry.txt` records
  `catalog=on|off`.
- **Table-by-table comparison:** a registry difference no longer refuses a comparison when both snapshots
  have `rules.tsv`. A table whose rules differ is not compared, with the reason (new `not_compared` column in
  `comparison.csv`, a clause in the VERDICT, and exit 1 under `--expect-no-content-change`). Still refused as a
  whole: different churn modes and different `catalog` settings. Snapshots from 0.1/0.2 keep the old check.
- Hashes and verdicts are unchanged for the same rules file: identity-checked against the v0.2.0 jar.

Phase 2: reference-by-content.

- **`--references=content`** (default `id`, unchanged results): a column that points at another table's key
  is hashed as the referenced row's content when that table's key churns. Same content with ids assigned in
  a different order is no change; a re-pointed child is. Mutually exclusive with `--across-databases`;
  `--reference-depth N` (default 3); cycles, dangling and unmatched ids are handled and counted.
- **Rules file:** `references:` per table (`schema.table.column`, or `{to:, via:, resolve: auto|always|never}`)
  and a top-level `resolvers:` for ids of any object type. Single-column foreign keys from the catalog are
  references too; a declared entry wins. ZFIN's file adds the `zfin-object` resolver (`record_attribution`,
  `zdb_active_data`) and the `gffs_psg_id` / `gffs_pg_id` references (harmless duplicates once #2146's
  foreign keys exist).
- **Explaining:** `references.tsv`, `<column>__ref_hash` in row files, `changed_via` in `comparison.csv` and
  `[may follow from changed rows it references: ...]` in the verdict. `rules --references content`.
- `--reference-depth N` is N hops (0 = none), negatives are refused. A parent's CTE is shared only between
  identical paths, so column order cannot change a hash; a resolved column's signature includes the parent's
  rules. The resolver works on integer columns, its pattern is checked by PostgreSQL, and `rules --format
  registry` exports everything (same-db, key, references, resolvers) with quoted names.
- Snapshots taken in different `--references` modes are refused. The bundled `zfin.yaml` changed (new SHA);
  hashes in id mode are identical to v0.2.0 (identity-checked).

Phase 3: natural keys.

- **`key: [cols]`** per table in the rules file. `compare` reports a keyed table's changes as **updated**
  (same key, other columns changed; `rows/<table>.updated.tsv` lists the columns with before and after values),
  lost, added, or **ambiguous** (a non-unique key with several changed rows: reported, not paired). New
  `comparison.csv` columns `key`, `updated`, `ambiguous`; verdict `~N updated`; updates and ambiguous keys count
  for `--expect-no-content-change`.
- Snapshots keep `hashes/<table>.key.md5` for keyed tables. A reference to a keyed table stands for its key.
  Tables with different keys in the two snapshots are not compared.
- ZFIN's `zfin.yaml` declares keys for `db_link` and `record_attribution`. Hashes in id mode are unchanged
  (identity-checked, including `db_link`); a snapshot has the extra key file for those two tables.
- Acceptance test reproducing CSVDiff's db_link + record_attribution case (lost attribution, re-numbered link
  unchanged, length change reported as updated).

After review (018):

- **Content mode bug fixed:** a row whose own columns are unchanged but whose referenced row changed is now a
  change (it was reported unchanged, because only the raw row hash was looked at); the real hash files are used
  whenever both snapshots have them.
- **A column added or dropped is a schema difference, not a rules difference:** the table is still compared and
  the note `schema differs: column x only in after` appears (`schema_note` column, verdict clause, exit 1 under
  `--expect-no-content-change`). To compare the common columns, exclude the new column and retake both.
- **Natural keys:** rows with a NULL in a key column are matched by content and counted (`null_key_rows`);
  duplicate copies no longer hide an update (before `{X,X}`, after `{X,Z}` is one update); a declared key that
  is not unique or has NULLs is warned about at snapshot time. The keyed classification streams the sorted key
  files and sorts its spill files on disk, so memory does not grow with the changes (see the 018 report for the
  5M-row measurement). `added`/`removed` row files of a keyed table no longer carry the `real_hash` column
  (as for tables without a key).
