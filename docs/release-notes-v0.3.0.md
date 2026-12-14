# v0.3.0 (in progress, branch `next`)

Phase 1: rules derived from the catalog.

- **`rules` command:** per column, hashed or excluded and the rule that decided it (name rule, catalog, rules
  file), foreign keys marked. `--format registry` exports the effective rules as YAML, `--check` lists the
  integer id columns that only the name rules exclude. `churn-columns` is a deprecated alias of
  `rules --format pipe`.
- **Catalog layer:** identity columns and `nextval()` defaults are generated surrogates and are excluded.
  On ZFIN this changes nothing (all 566 tables have the same excluded columns with and without it); for a
  database that names its keys otherwise it excludes them. `--no-catalog` gives the 0.2.0 result.
- **`rules.tsv`** in every snapshot: the role and source of every column; `registry.txt` records
  `catalog=on|off`.
- **Table-by-table comparison:** a registry difference no longer refuses a comparison when both snapshots
  have `rules.tsv`. A table whose rules differ is not compared, with the reason (new `not_compared` column in
  `comparison.csv`, a clause in the VERDICT, and exit 1 under `--expect-no-content-change`). Still refused as a
  whole: different churn modes and different `catalog` settings. Snapshots from 0.1/0.2 keep the old check.
- Hashes and verdicts are unchanged for the same rules file: identity-checked against the v0.2.0 jar.
