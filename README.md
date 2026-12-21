# db-snapshot-tools

Compare two PostgreSQL databases (or one database before and after a change) table by table.
Take a snapshot of each, then compare the snapshots. The report says, per table, how many rows
were added and removed, and ends with a one-line verdict: was any content added or lost, or only
duplicate copies of rows that were already there?

It was written for [ZFIN](https://zfin.org), to check what a data-load change did to the database,
and works on any PostgreSQL database. One self-contained jar, Java 21 or later, no installation.

- A snapshot is a directory of plain files: a per-table summary (row count, content hash) and,
  if you ask, every row's hash and the rows themselves.
- Hashing and sorting happen inside PostgreSQL; the results stream to disk, so memory use does not
  grow with table size (about 0.5 GB of JVM for ZFIN's 566 tables).
- Comparing needs no database: it reads the two directories.
- Columns that churn without meaning anything (timestamps, regenerated surrogate ids) can be left
  out of a second, "real" hash, so a rebuilt table with new ids does not look like a rewrite.

## Quick start

Download `db-snapshot-tools.jar` from the
[latest release](https://github.com/rtaylorZFIN/db-snapshot-tools/releases/latest), then:

```bash
# any database
java -jar db-snapshot-tools.jar snapshot --db mydb --host localhost --user me --with-hashes --outdir before
# ... run the load, or the other database ...
java -jar db-snapshot-tools.jar snapshot --db mydb --host localhost --user me --with-hashes --outdir after
java -jar db-snapshot-tools.jar compare --before before --after after --out diff
```

The last lines of the output look like

```
VERDICT: no content added or lost; 199,005 duplicate copies removed (public.pheno_term_fast_search)
```

or `VERDICT: content changed in 2 tables: public.a (+1 added, -1 lost), public.b (-1 lost)`.

### In a ZFIN stack

A ZFIN stack sets `ZFIN_PROPERTIES_PATH`, so no connection flags are needed. Use ZFIN's rules
(`--registry zfin`, [its rules file](https://github.com/rtaylorzfin/db-snapshot-tools/blob/main/src/main/resources/io/github/rtaylorzfin/dbsnapshot/registries/zfin.yaml), and below) and a path inside the worktree, because `z run` starts a fresh container
and anything under `/tmp` is gone when it exits:

```bash
z run -- java -jar db-snapshot-tools.jar snapshot --registry zfin --with-rows --outdir cmp-out/before
```

### How to connect

In order: `--jdbc-url URL`; else the `JDBC_URL` line of the Java properties file named by the
environment variable `ZFIN_PROPERTIES_PATH` (what ZFIN's stacks set); else `--db NAME` on
`localhost`. `--host` and `--db` replace the host and database of whichever URL was found.
`--user` (or `PGUSER`) and `PGPASSWORD` supply credentials; otherwise the PostgreSQL driver's
defaults apply, including `~/.pgpass`.

## Commands

Run any command with `--help`. A flag wins over its environment variable (shown in brackets).

### `snapshot`

Writes under `--outdir` (created with parents; there is no default location):

```
summary.csv                       one row per table: row count, content hash, excluded columns, real hash
mode.txt                          same-db or across-databases (see below)
registry.txt                      the rules used: name, origin, SHA-256 of the rules, same-db columns left out
rules.tsv                         the rules each column had: role, the rule that decided it, foreign key (see `rules`)
rules.yaml                        a copy of the rules file used, byte for byte (a one-line comment with no --registry)
hashes/<schema>.<table>.md5       sorted per-row hashes                      (--with-hashes)
hashes/<schema>.<table>.real.md5  same, over the meaningful columns          (tables with churn columns)
rows/<schema>.<table>.rows.tsv    every row, keyed by its real hash          (--with-rows)
```

| Flag | |
|---|---|
| `--outdir DIR` | where to write (required) `[OUTDIR]` |
| `--tables a.b,c.d` | only these `schema.table` names; a name that matches no table is an error `[TABLES]` |
| `--schemas s1,s2` | only these schemas (default: all user schemas) `[SCHEMAS]` |
| `--exclude REGEX` | skip tables whose `schema.table` matches (Java regex) `[EXCLUDE]` |
| `--with-hashes` | also write the per-row hashes (needed for exact row counts and the verdict) |
| `--with-rows` | also write every table's rows; implies `--with-hashes` `[ROWS=1]` |
| `--force` | replace an existing snapshot in `--outdir` (otherwise an existing `summary.csv` is refused) |
| `--references id\|content` | `id` (default) hashes a column that points at another table as its id; `content` as the content of the row it points at, when that table's key churns (below). Excludes `--across-databases`. `--reference-depth N`: hops to follow, 0 = none (default 3). Without `--catalog` only the rules file's `references:` count |
| `--catalog` | also read the database catalog: columns the database generates (identity or `nextval()` default) count as churn, and single-column foreign keys count as references for `--references content`. **Off by default**: name rules plus the rules file alone decide, as in 0.2. Recorded in the snapshot; two snapshots must agree on it to be compared |
| `--registry SPEC` | churn column rules: a file, or a bundled name such as [`zfin`](https://github.com/rtaylorzfin/db-snapshot-tools/blob/main/src/main/resources/io/github/rtaylorzfin/dbsnapshot/registries/zfin.yaml) (see `registries`, below; default: none) `[REGISTRY]` |
| `--across-databases` | see "Comparing two different databases" |
| `--db`, `--host`, `--user`, `--jdbc-url` | the connection `[DBNAME, PGHOST, PGUSER]` |

Without `--with-hashes` a snapshot is quick and writes only `summary.csv`; the comparison then has
counts and a changed / unchanged flag per table, and the verdict says it cannot tell content from
duplicates. On a full ZFIN database, `--with-hashes` takes about 15 minutes and 4-5 GB.

### `compare`

`compare --before DIR --after DIR --out DIR [--no-rows] [--expect-no-content-change]`

Writes `comparison.csv` and, when both snapshots have `rows/`, the rows behind each real change to
`rows/<schema>.<table>.added.tsv` (only in after) and `.removed.tsv` (only in before). It prints a
summary table and a final `VERDICT:` line. It refuses two snapshots taken in different modes or with
different registries (exit status 2, nothing written), because their real hashes leave out different
columns.

`comparison.csv` columns: `before_count, after_count, delta`; `rows_added, rows_removed` (full rows
on one side only); `real_rows_added, real_rows_removed` (the same, leaving out `excluded_cols`);
`status` (added, removed, changed, unchanged); and the split of the real churn:

- `dup_copies_removed` / `dup_copies_added`: extra copies of a row that exists on both sides. Losing
  one of two identical rows is one duplicate copy removed.
- `content_lost` / `content_added`: rows whose content is only in before / only in after. A whole
  table added or removed counts here.
- `judged_without`: columns left out only because of `--across-databases`.

The verdict is information, not a test: the exit status is 0 whatever it finds. With
`--expect-no-content-change` the exit status is 1 when content was added or lost, or could not be
determined (for example, snapshots without hashes). Duplicate copies alone do not count.

### `rules`

`rules [--registry SPEC] [--across-databases] [--catalog] [--schemas ...] [--format F] [--check] [schema.table ...]`
shows, for each column, whether the real hash counts it and which rule decided:

```
public.pheno_term_fast_search
  ptfs_pk_id                 excluded  name rule: integer id
  ptfs_term_zdb_id           hashed    reference -> public.term.term_zdb_id; hashed as id (default: hashed)
  ptfs_created_date          excluded  name rule: date/time
  ptfs_psg_id                hashed    reference -> public.phenotype_observation_generated.psg_id; hashed as id (rules file: same-db (...))
```

The layers are the name rules, then, with `--catalog`, the database catalog (identity and `nextval()` columns
are generated surrogates and are excluded; single-column foreign keys are marked as references), then the
rules file, each overriding the one before. Without `--catalog` (the default) the catalog layer is absent,
as in 0.2. `--format registry` prints a YAML rules file that freezes the effective rules (what the catalog
excluded becomes `exclude`; `same-db`, `key`, `references` and `resolvers` are kept; names are quoted), so
it gives the same rules with or without `--catalog`; `--format pipe` prints `schema|table|excluded|meaningful`;
`--check` lists the integer id columns excluded only by their name, the guesses a rules file may need to
correct (it reads the catalog itself, since it lists what the catalog does not explain).
Use it to check the rules before a long snapshot. `churn-columns` is the deprecated name of
`rules --format pipe`.

### Exit status and output permissions

0 ok, 1 failure (or `--expect-no-content-change` violated), 2 usage error. Every directory and file
the tools create is made group-writable (directories `2775`, files `664`, by an explicit chmod, so
a umask does not matter). In a container that runs as another user than you, you can then still
copy into, delete or overwrite the output from the host, provided you share the group.

## The rules: which columns are churn

The real hash leaves out columns that change on every load without meaning anything:

- date, time and timestamp columns;
- integer, bigint and smallint columns named `id` or `*_id`;
- a single-column integer primary key, whatever its name.

With no `--registry` only these automatic rules apply, which keeps the tool generic. A rules file
adds table-specific rules. A rules file is YAML (`#` comments):

```yaml
version: 1
tables:
  public.t:
    exclude: [load_name, batch]   # churn the automatic rules miss
    include: [other_id]           # a meaningful integer *_id the rules would drop
    same-db: [ptfs_psg_id]        # include, but exclude with --across-databases
```

Parsing is strict. An unknown key or rule type, a `version` other than 1, a tab, a duplicate key, a
single value where a list belongs, or a column named under two rule types is an error that names the
file and line, for example `rules.yaml:5: unknown rule type 'exlcude' for public.t (expected exclude,
include or same-db)`. Nothing is guessed. **The old whitespace-separated TSV format is not read any
more** (since 0.2.0; only ZFIN's bundled file ever used it): a `.tsv` file is refused with a pointer
here.

`--registry FILE` reads a file; `--registry zfin` is ZFIN's own rules, bundled in the jar for
convenience: [`registries/zfin.yaml` on GitHub](https://github.com/rtaylorzfin/db-snapshot-tools/blob/main/src/main/resources/io/github/rtaylorzfin/dbsnapshot/registries/zfin.yaml) is the file in the repository, and
`registries show zfin` prints the copy inside the jar you actually have (`registries` lists the
bundled ones, with size and SHA-256; neither needs a database). Changing
the bundled rules means a new release of this tool; to use different rules, pass a file. Each
snapshot prints a `Rules:` line first (e.g. `Rules: zfin (bundled in the jar, sha256 47b139657868; see
'registries show zfin')`), keeps a copy of the rules as `rules.yaml` and records their name, origin and
SHA-256 in `registry.txt`; `compare` prints the line for both sides, and refuses a mismatch, naming the two
`rules.yaml` files so they can be diffed. The SHA is that of the YAML file, so snapshots taken with 0.1.x
(a TSV file's SHA) are refused against 0.2.0 ones: retake the older side.

## Hashing a reference by the row it points at (`--references=content`)

Some ids are assigned afresh by each load (`ptfs_psg_id`, a ZDB-DBLINK- id). With `--references=content`
a column that points at another table's key is hashed as the **content** of that row (the parent's real
hash), not as the id, so the same content with different ids is no change, and a row re-pointed to a
different parent is. It is right within one database and across databases, and it makes `same-db` and
`--across-databases` unnecessary for the columns it resolves (the two flags are mutually exclusive).

- **What is a reference:** an entry under `references:` in the rules file, or, with `--catalog`, a
  single-column foreign key from the catalog (the rules file wins). Without `--catalog` only the rules
  file's entries count, so a `content` snapshot differs from an `id` one only in the references you declared
  (ZFIN's `zfin.yaml` declares what it needs). `{via: name}` uses a `resolvers:` entry for ids of any object
  type: it reads a lookup table (type -> table, key column) at snapshot time. ZFIN's `zfin-object`
  resolver covers `record_attribution` and `zdb_active_data`; the four tables that point at a `db_link`
  (`db_link_assembly`, `one_to_one_accession`, `reference_protein`, `expression_experiment2`) are declared directly.
- **When it is resolved:** only when the target table's own rules exclude its key (the id is re-created by
  each load). A stable key stays a plain id. `resolve: always|never` overrides it per reference.
- **Safeguards:** the target must be unique; recursion stops at `--reference-depth` hops (3 by default;
  0 follows nothing) and at cycles (the column stays an id, and `references.tsv` and the console say so);
  a resolved column's signature includes the parent's rules, so changing the parent's rules makes the
  child "not compared" too; NULL stays NULL; an id with no parent row hashes
  as `dangling` and is counted, as are ids the resolver cannot place.
- **Explaining:** `references.tsv` lists each resolved column; the row files carry `<column>__ref_hash`;
  `comparison.csv` has `changed_via`, and the verdict says when a table changed because a table it
  references changed. `rules --references content` shows what would be resolved and why.
- Snapshots taken with different `--references` settings are refused. Cost on ZFIN: see
  [docs/design-hash-referenced-row.md](docs/design-hash-referenced-row.md).

## Natural keys: an updated row, not a loss plus an add

Without a key a row is its content, so "the same link with a changed `dblink_length`" is one row lost and one
added. Declare a `key:` per table (the columns that say *which* row it is) and it is one **updated** row
that names the column:

```yaml
tables:
  public.db_link:
    key: [dblink_linked_recid, dblink_acc_num, dblink_fdbcont_zdb_id]
    exclude: [dblink_zdb_id, dblink_info]
```

With a key, `compare` classifies each key as unchanged, **updated** (same key, other columns changed: listed in
`rows/<table>.updated.tsv` with the before and after values, needs `--with-rows` for the values), lost,
added, or **ambiguous** (a key that is not unique, with several changed rows on a side: reported with all its
rows in `rows/<table>.ambiguous.tsv`, never guessed). Per key, the rows both sides share are paired off first;
if one distinct row is left on each side it is an update, even when there were duplicate copies (before
`{X, X}`, after `{X, Z}` is one update X to Z; the surplus copies are noted). A row with a **NULL in a key
column** has no key: it is matched by content as without a key, and counted (`null_key_rows`, and a console
line). At snapshot time a warning says when a declared key is not unique or has NULLs. `comparison.csv`
gets `key`, `updated`, `ambiguous` and `null_key_rows` columns and the verdict says `~1 updated`. The
classification streams the sorted key files and sorts its spill files on disk, so memory does not grow with
the number of changed rows. A reference to a keyed table stands for its key, so a changed link
does not move every attribution that points at it. A snapshot keeps `hashes/<table>.key.md5` for each keyed
table (twice the size of the real hash file). Key columns must count towards the real hash; the two snapshots
must declare the same key. This is the same idea as ZFIN's `CSVDiff` (key, ignore, compared-but-not-matched),
which the GO load jobs use for curator workbooks; those stay as they are. See
[docs/design-natural-keys.md](docs/design-natural-keys.md).

## A column added or dropped between the snapshots

That is a change of the data, not of the rules. The table is still compared (its rows show as lost and
added, as in 0.2), `comparison.csv` has a `schema_note` column (`schema differs: column w only in after`), the
verdict says `schema differs in N tables: ...` and counts it as a content change for
`--expect-no-content-change`, even when no hash moved. To compare only the columns both snapshots have, put
the new column in the table's `exclude:` list and retake both snapshots.

## Comparing two different databases (`--across-databases`)

Some ids are stable across reruns of one database but are assigned afresh by each independent load.
ZFIN's `ptfs_psg_id` (in `pheno_term_fast_search`) is one. Compared across two databases, such a
column shows rows that differ with no real change. When the two snapshots come from different
databases, take **both** with `--across-databases`: the rules file's `same-db` columns are then left
out of the real hash (without the flag they count, as `include`). The mode is recorded in `mode.txt`.

**The trade-off.** Without `ptfs_psg_id` a `pheno_term_fast_search` row is only (term, tag,
is_direct), so unrelated rows look identical. A row re-pointed to a different phenotype statement is
not noticed, and a row lost from statement A counts as a "duplicate copy removed" whenever statement B
has the same term. The tool says so: for every table that had columns left out this way, `comparison.csv`
has them in `judged_without`, the console marks the table `(judged without ...)`, and the verdict
reads "no content added or lost **at the level compared**" with the table annotated, for example

```
VERDICT: no content added or lost at the level compared; 199,005 duplicate copies removed (public.pheno_term_fast_search [judged without ptfs_psg_id])
```

At ZFIN the backstop is matching the content of `phenotype_observation_generated` between the two
databases, which is where the statements themselves live. Use `--across-databases` for comparisons
between databases only, not for before / after on one database.

## Build and test

```
./gradlew build          # tests, and build/libs/db-snapshot-tools.jar
./gradlew test
```

The unit tests need nothing. The database tests create and drop a scratch schema in a PostgreSQL
that may be written to, named by the environment variable `SNAPSHOT_TEST_JDBC_URL` (for example
`jdbc:postgresql://localhost:5432/postgres?user=postgres&password=postgres`); without it they are
skipped. CI runs them against a PostgreSQL service container (rather than Testcontainers: no Docker
inside the build, and the same setup works anywhere) and sets `SNAPSHOT_TEST_REQUIRED`, so a missing
database fails the build instead of skipping the tests.

Pushing a tag `vX.Y.Z` builds the jar with that version and attaches it to a GitHub release
(`.github/workflows/ci.yml`). `java -jar db-snapshot-tools.jar --version` prints it.

## Possible future work

**Run from the dev-stacks orchestrator.** The jar could be the first "z extension", installed and run
as, say, `z tool db-compare <stack-a> <stack-b>`, with `z` handling stack names and output directories.

## License

BSD 3-Clause, see [LICENSE](LICENSE).
