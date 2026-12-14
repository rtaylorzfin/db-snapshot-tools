# Design: natural keys, so a changed row is one update and not a loss plus an add

Status: **built in 0.3.0** (see "As built" at the end). Facts about ZFIN are from a dev stack's database and from the ZFIN
sources (`CSVDiff`, `CSVMerge`, `mgte_csvdiff.sh`). Companions:
[design-hash-referenced-row.md](design-hash-referenced-row.md) (reference-by-content, which this
builds on) and [design-catalog-rules.md](design-catalog-rules.md) (per-table comparison).

## The gap

Without a key a row is its content. "The same db_link with a changed `dblink_length`" therefore
reads as one row **lost** and one row **added**, and the reviewer has to notice that the two are the
same link. With a key (the columns that say *which* row it is) the same change is one row
**updated**, and the report can name the column: `dblink_length: 1200 -> 1350`.

## What ZFIN already has: `CSVMerge` + `CSVDiff`

`org.zfin.datatransfer.util.CSVMerge` and `CSVDiff` (Gradle tasks `csvMergerTask` and `csvDiff` in
`console.gradle`; tests in `test/org/zfin/datatransfer/util/CSVDiffTest.java`). Production GO load
jobs use them for curator-facing QC workbooks: `server_apps/DB_maintenance/gafLoad/mgte_csvdiff.sh`,
called from the `Load-GAF-GOA_m`, `Load-GPAD-GO-Central_m` and `Load-GPAD-Noctua_w` job configs.

```
gradle csvMergerTask --args="before_db_link.csv before_recattrib.csv dblink_zdb_id recattrib_data_zdb_id recattrib_source_zdb_id /tmp/combined.csv"
gradle csvDiff --args="dblink_cmp_ before_combined.csv after_combined.csv dblink_linked_recid,dblink_acc_num,dblink_fdbcont_zdb_id,recattrib_source_zdb_id dblink_info,dblink_zdb_id"
```

`CSVMerge` joins `db_link` to `record_attribution` by hand, appending the attributions' sources to
each link as one pipe-joined column. `CSVDiff` then takes a **key** (the columns a row is matched
on) and an **ignore** list (the columns that churn). Columns in neither list are *compared but not
matched*: a change there is an update. It reports adds, deletes and updates, in that order of
elimination (exact matches first; then rows whose only difference is in ignored columns; then
updates; what is left over is deletes and adds). Since ZFIN-8948 it is multiplicity-aware: rows in
a key group are paired one for one, so a key that is not unique no longer drops rows.

The mapping to this tool is direct, which is the point:

| CSVDiff | db-snapshot-tools |
|---|---|
| key | **`key:`** (new) |
| ignore | `exclude:` (churn columns, left out of the real hash) |
| neither (compared, not matched) | the other meaningful columns: a change is an **update** |
| the manual `CSVMerge` join | a reference resolved by content (below) |

`mgte_csvdiff.sh` is a good statement of why this matters: it deliberately keeps `protein_acc` and
`qualifier_flag` out of both lists so that an isoform reassignment or a NOT/positive flip surfaces
as an **update**, and not as a disappearance plus a reappearance (or, worse, not at all).

## 1. Rules file

A per-table `key:` list of column names, next to the other rule types:

```yaml
tables:
  public.db_link:
    key: [dblink_linked_recid, dblink_acc_num, dblink_fdbcont_zdb_id]
    exclude: [dblink_zdb_id, dblink_info]
  public.record_attribution:
    key: [recattrib_data_zdb_id, recattrib_source_zdb_id, recattrib_source_type]
    references:
      recattrib_data_zdb_id: {via: zfin-object}
```

Rules: key columns must be **meaningful** (not excluded by any rule; a key on a churn column is an
error naming both), must exist, and are checked like the other rule types by the strict parser. A
table without `key:` behaves exactly as today.

**Key columns can be resolved references.** That is how `record_attribution` works without
`CSVMerge`: its `recattrib_data_zdb_id` is an id of any object, re-created for DBLINKs by every
load. Resolved (see the reference design), it stands for the db_link row. One refinement is needed
here, and it is the important one:

> **A reference resolves to the target's *key hash* when the target table declares a key, and to
> its real hash otherwise.**

Otherwise a changed `dblink_length` would change the db_link's real hash and so also the resolved
value in every `record_attribution` row pointing at it, turning one link update into "every
attribution of that link lost and added". With the key hash, the attribution rows keep pointing at
*the same link*, which is what they mean. The two tables are then reported separately: `db_link`
has an update, `record_attribution` is unchanged.

(Check on this stack: `db_link` is unique on `(dblink_linked_recid, dblink_acc_num,
dblink_fdbcont_zdb_id)`, 1,270,825 groups for 1,270,825 rows. `record_attribution` is **not** unique
on `(recattrib_data_zdb_id, recattrib_source_zdb_id)`: 56,152 groups of up to 4 rows; adding
`recattrib_source_type` makes it unique. Keys have to be chosen with the data in front of you, and
the tool must say when one is not unique; see section 2.)

## 2. Classification with a key

For each table with a key, group rows by key hash on both sides:

| In the group | Result |
|---|---|
| a row with this key and the same content on both sides | **unchanged** |
| the key on both sides, content differs (exactly one leftover row each side) | **updated**, with the changed columns listed |
| the key on the before side only | **lost** |
| the key on the after side only | **added** |

"Same content" is the real hash, as now: columns excluded by the rules never make an update.
Differences in a *key* column cannot be an update by definition: a different key is a different row.
Rows that are exact copies of each other (same key, same content) are the duplicate copies of today's
classification and are counted as before.

**A duplicate key is reported, not resolved.** If, after exact matches are removed, a key has more
than one leftover row on either side (before 2, after 1; or 2 and 2), which before-row became which
after-row is a guess. CSVDiff pairs them in file order; this tool should not. Such a group is
reported as **ambiguous**: counted in its own column, the rows of the group written to
`rows/<table>.ambiguous.tsv` (all before rows, then all after rows, with the key), and **not**
counted as updated or as lost/added. The verdict says so, and `--expect-no-content-change` treats an
ambiguous group as a content change. The summary also prints, per table, how many keys are not unique
(`key not unique: 56,152 groups, up to 4 rows`), which is the first thing to fix in the rules file.
The row-level view of an ambiguous group is exactly what a person needs to decide.

## 3. Storage: what a snapshot must keep

Hashes alone say *that* a keyed row changed, not *which column*. Two pieces are needed:

1. **A key file**, `hashes/<schema>.<table>.key.md5`: one line per row, `key_hash<TAB>real_hash`,
   sorted. `compare` merges two of these exactly as it merges the `real.md5` files today: a key group
   on both sides with different real hashes is an update. The key hash is the md5 of the key
   columns' values (a resolved reference contributes its target's key hash). Cost: two hashes per row
   instead of one. For `db_link` that is about 1.27 M x 66 bytes = 84 MB against 42 MB for `real.md5`,
   and a sort on the key hash; the real-hash file stays, so nothing today changes for unkeyed use.
2. **Row values, to name the columns.** Today `--with-rows` writes `rows/<t>.rows.tsv` with every row
   keyed by its real hash, and `compare` reads from it only the lost and added rows after the hash
   merge has decided which they are. For a keyed table the file should be keyed (sorted) by key hash
   too, so `compare` can stream the before and after rows of an updated key together and diff them
   column by column, with no memory growth. Without `--with-rows` the update is still **counted**,
   and the table's row in `comparison.csv` says `changed columns: not recorded (use --with-rows)`.
   An alternative, one md5 per column per row, would name columns without rows but costs about
   `columns x 33` bytes a row (db_link: roughly 200 MB), more than the rows themselves are worth
   keeping for a table this size; not recommended.

Rows are only kept for tables that declare a key and are selected by `--tables` and `--with-rows`,
so the large tables are not affected unless someone keys them. Largest keyed candidates on this
stack: `record_attribution` 4.16 M rows and `db_link` 1.27 M rows.

Compare refuses a table whose key differs between the snapshots (the per-table comparison in the
catalog-rules design), and says which side has which key.

## 4. Output

- `comparison.csv`: new columns `updated` (keys with one changed row) and `ambiguous` (keys with
  unpairable leftovers), and `key` (the key columns, or empty). `lost` and `added` keep their meaning
  for a keyed table: a key on one side only. `rows_added` / `rows_removed` (raw) and the duplicate
  copy columns are unchanged.
- `rows/<schema>.<table>.updated.tsv`: one line per changed column of an updated row, in long form so
  a wide table stays readable: `key columns... <TAB> column <TAB> before <TAB> after`, COPY text
  format like the other row files. Sorted by key. `rows/<table>.ambiguous.tsv` as above.
- `rows/<table>.added.tsv` and `.removed.tsv`: only keys on one side, as expected.
- Console table: `~updated` beside `+added -lost`.
- Verdict: `content changed in 2 tables: public.db_link (~1 updated), public.record_attribution
  (-1 lost)`. An update counts as a content change for `--expect-no-content-change`. A snapshot pair
  with only updates reads `content updated in ...`, not "no content added or lost".

## 5. Acceptance test: reproduce CSVDiff's `db_link` + `record_attribution` case

In a scratch schema, two tables shaped like the real ones: `db_link(dblink_zdb_id, dblink_linked_recid,
dblink_acc_num, dblink_fdbcont_zdb_id, dblink_length, dblink_info)` and `record_attribution(
recattrib_data_zdb_id, recattrib_source_zdb_id, recattrib_source_type)`, with `db_link` rules
`key` as above, `exclude: [dblink_zdb_id, dblink_info]`, and `record_attribution`'s `recattrib_data_zdb_id`
a (direct) reference to `db_link.dblink_zdb_id` and part of its key. Before:

| link | attributions |
|---|---|
| L1 | two (A, B) |
| L2 | one |
| L3 | one |

After (a second "load": every `dblink_zdb_id` and `dblink_info` is new):

1. **L1 loses one of its two attributions** (B). Expected: one `record_attribution` row **lost**; L1
   in `db_link` unchanged.
2. **L2 is re-numbered with the same content** (new `dblink_zdb_id`, new `dblink_info`). Expected:
   `db_link` **unchanged** for L2, and its attribution row **unchanged** (it resolves to L2's key
   hash, which did not change).
3. **L3's `dblink_length` changes.** Expected: `db_link` **updated**, `changed columns:
   dblink_length`, before and after values in `updated.tsv`; its attribution row **unchanged**.

The expected verdict names `public.db_link (~1 updated)` and `public.record_attribution (-1 lost)`.
Add a fourth case for the duplicate-key rule (two before-rows and one after-row sharing a key,
all different): reported **ambiguous**, not paired. The test needs reference-by-content with the
key-hash refinement above for the `record_attribution` side; without it, cases 2 and 3 fail the way
described in section 1. The same case on the real tables (`CSVDiff`'s own inputs) is the check that
the two tools agree about what changed, with the one difference noted below.

One difference to expect: `CSVMerge` collapses a link's attributions into one pipe-joined column that
is part of `CSVDiff`'s key, so in the workbook a link losing an attribution appears as that merged
row deleted and added. Here the attribution row is the unit and is simply lost.

## 6. Relationship to CSVDiff

This does **not** replace the GO load jobs' QC workbooks. Those are curator-facing Excel files built
from purpose-made snapshots (`mgte_snapshot.sh`), with sheets, a "retained" and "updates ignored"
vocabulary and hand-tuned keys per organization. They are working, in production, and are left
alone: no change to `CSVDiff`, `CSVMerge`, `mgte_csvdiff.sh` or the Jenkins job configs. The natural
keys here serve a different reader (a developer checking what a code change did to a whole database,
table by table) and use the same idea, so the key and ignore lists in the GO scripts are a useful
reference for writing ZFIN's `key:` entries.

## Cost and risks

- **Choosing keys is the hard part, not the code.** A wrong key (too coarse) makes ambiguous groups;
  a key containing a column that churns turns updates back into loss plus add. The summary line about
  non-unique keys and the strict "key on an excluded column" error are the guard rails.
- **Updates inside a keyed table ripple through references by key hash only.** Tables that reference a
  keyed table by *content hash* (no key declared on the target) still change when the target changes,
  as the reference design already says.
- **Snapshot size** grows by the key file and, with `--with-rows`, a second sort order of the row file.
- **Not built, so not measured:** the sort on key hash for the 4 M-row table, and the join for the
  resolved key hash.

## Suggested order of work

1. `key:` in the strict parser, with the checks (exists, meaningful), and a `rules` listing that
   shows keys and their uniqueness on the database at hand. No hashing change.
2. Key file in snapshots and the key-group merge in `compare`, counting updates and ambiguous groups
   (no column names yet).
3. Row files keyed by key hash and `updated.tsv` with the changed columns.
4. Key-hash resolution for references; the acceptance test above; verdict wording.
5. Run the acceptance case on the real `db_link` + `record_attribution` pair and compare with the
   workbook `CSVDiff` produces for the same before / after.

## As built (0.3.0)

- **Rules file:** `key: [cols]` per table (strict parser: a list, not empty, no repeats). At snapshot time a key
  column must exist and must count towards the real hash; one that the rules exclude is an error naming the
  rule. A key column may be a resolved reference.
- **Snapshot:** `hashes/<schema>.<table>.key.md5`, one line `key_hash<TAB>real_hash`, sorted (written with
  `--with-hashes`, only for tables that declare a key); `rules.tsv` records `# key.<table>=a,b`. On
  `db_link` (1.27 M rows) the key file is 84 MB (the real hash file 42 MB) and the snapshot takes 25 s.
- **A reference stands for the target's key** when the target declares one (else for its real hash), in the
  child's real hash too. So a changed `dblink_length` is an update of the link and does not move every
  attribution that points at it.
- **Compare:** a table is keyed when both snapshots recorded the same key; a different key is "not compared
  (rules differ: key is [a] in before, [a,b] in after)". Per key, after exact matches: one row each side is
  **updated**; one side only is **lost** / **added**; several on a side and some on the other is
  **ambiguous** (counted per key group, not paired); extra copies of a row that exists on both sides are
  duplicate copies as before. (Memory: see "After review" below; it no longer grows with the changes.)
- **Output:** `comparison.csv` ends `..., changed_via, key, updated, ambiguous`; `rows/<t>.updated.tsv`
  (`key columns, column, before, after`, one line per changed column; columns the rules leave out are not
  compared, a resolved reference is compared by what it resolved to; (the 100,000-row cap was removed after review) with a
  `# truncated` line, the count stays exact); `rows/<t>.ambiguous.tsv` (`side` + the rows of the groups);
  `added.tsv` / `removed.tsv` hold only keys on one side. The console prints a `keyed <t> [key]: ~U updated,
  G ambiguous key(s)` line. The verdict is `content changed in N tables: t (+a added, -l lost, ~u updated,
  g ambiguous keys)`; an update or an ambiguous key counts as a change for `--expect-no-content-change`.
  (The design wrote "content updated"; one wording, "content changed", is used so scripts match one phrase.)
- **Without `--with-rows`** an update is counted but its columns are not named (there are no row values).
- **Acceptance test:** `naturalKeysReproduceTheCsvDiffDbLinkAndRecordAttributionCase` (automated, scratch
  schema): the lost attribution is reported, the re-numbered link and its attribution are unchanged, the
  length change is one updated row `len  30  33`. Verdict: `dbl (~1 updated), ra (-1 lost)`.
- **ZFIN's `zfin.yaml`** declares keys for `db_link` and `record_attribution` (the latter unique on this
  stack: 0 duplicate groups). Other tables: none, since I found no other obvious natural key.

## After review (018)

An independent review of 0.3.0 found four problems with the keyed classification; all are fixed:

- **NULL keys.** Every row with a NULL in a key column hashed to `md5('()')`, so unrelated rows paired as
  "updated" or piled into one giant group. Such rows now have the key hash `null:<real hash>`: they form no key
  group, are matched by content as without a key, and are counted (`null_key_rows`, a console line). A snapshot
  warns when a declared key has NULLs or is not unique (counted while the key file is written, no extra query;
  recorded as `# keystats.<table>=...` in `rules.tsv`). A reference to a keyed table follows the same rule.
- **Duplicates and updates.** Per key, exact matches are paired off, then what is left on each side is the
  *pool*. One distinct row in each pool is an update, even when copies are involved: before `{X, X}`, after
  `{X, Z}` is one update X to Z (a copy of X became Z, the other is unchanged), because the key says it is the
  same thing and nothing else could be meant. Surplus copies beyond the pair are noted: lost or added when that
  row is absent from the other side, duplicate copies when it is present. Several different rows in a pool are
  ambiguous, as before. Only surplus copies of rows both sides have, with nothing else left, are duplicate
  copies (as without a key).
- **Memory.** The sets of changed hashes are gone. A key group is merged line by line from the two sorted key
  files; the rows to list go to spill files, which are sorted on disk (runs of 400,000 lines, merged) and joined
  with the sorted rows files by streaming. What stays in memory is one key group's pool, capped at 10,000
  distinct rows (a bigger group is still counted exactly; its rows are not listed, and that is said). The spill
  directory is removed table by table.
- **Row files.** `removed`/`added` of a keyed table no longer carry the `real_hash` column, like those of a table
  without a key; `ambiguous` has a `side` column first.
