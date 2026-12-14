# Design: hash the referenced row instead of the id

Status: **built in 0.3.0** (`--references=content`; the section "As built" at the end says what was decided while building). Facts below are from ZFIN's database on a dev stack.
Companion: [design-catalog-rules.md](design-catalog-rules.md) (catalog-derived rules, per-table comparison).
Rules files are YAML since 0.2.0; examples here use that format.

## Problem

`pheno_term_fast_search.ptfs_psg_id` points at `phenotype_observation_generated.psg_id`, a surrogate
that two independently loaded databases assign in different orders. Today the tool either counts the
id (right within one database, noise across two) or leaves it out with `--across-databases` (no noise,
but a row re-pointed to a different statement goes unnoticed, and unrelated rows can pair off as
duplicates). The idea: replace the id in the hash by the content of the row it points at, so
"psg_id 764154069" becomes "the phenotype statement with this content".

## 1. Finding references

**Declared foreign keys, from the catalog.** `pg_constraint` where `contype = 'f'` gives, per
constraint, `conrelid`, `conkey` (referencing columns), `confrelid`, `confkey` (referenced columns).
Only single-column keys whose referenced column is a unique key matter here (a composite key can be
hashed as a tuple of parent lookups, later). In ZFIN, `ptfs_psg_id` has a declared key
(`pheno_term_fast_search_psg_fk` -> `phenotype_observation_generated(psg_id)`); 714 foreign keys exist
in `public`, most of them to text ZDB ids that are already stable and need no treatment. Rule: a
reference is replaced by its parent's hash only when the referencing column is *churn-like* (the
column that today the auto rules exclude, or a `same-db` column), so text ZDB ids keep hashing as
themselves and the cost stays on a handful of columns.

**Undeclared references, from the rules file.** `genotype_figure_fast_search` has foreign keys for
fig, morph, fish and geno but none for `gffs_psg_id` / `gffs_pg_id`. A new rule type, `references`,
declares one (rules files are YAML, see the README):

```yaml
tables:
  public.genotype_figure_fast_search:
    references:
      gffs_psg_id: public.phenotype_observation_generated.psg_id
      gffs_pg_id: public.phenotype_source_generated.pg_id
```

A declared reference wins over the catalog's. The strict parser reads `references` only once this is
built; until then it is an "unknown rule type" error like any other.

**Surrogate keys from the catalog** replace some of the auto rules' name guessing (`id`, `*_id`):
a column is a generated surrogate when `pg_attribute.attidentity <> ''` (identity column) or its
default is `nextval(...)` (`pg_attrdef`; `pg_get_serial_sequence` also finds owned sequences). In ZFIN
`ptfs_pk_id`, `psg_id` and `gffs_serial_id` are all `nextval` columns. That is stronger than "integer
column named id", and catches `psg_id` / `ptfs_pk_id` style names. It does not catch an integer that
merely *refers* to a surrogate (that is what the reference rule is for), and some ZFIN keys are
filled by triggers or `INSERT ... SELECT`, so the name rules stay as a fallback.

## 2. What replaces the id in the hash

The parent's **real hash** (md5 of its meaningful columns), evaluated the same way for the parent
as for any table: its own churn columns are left out, and its own references are replaced in turn.
This is recursive: `phenotype_observation_generated.psg_pg_id` references
`phenotype_source_generated(pg_id)` (declared key `phenotype_warehouse_foreign_key`), so a ptfs row's
hash would cover the statement and, through it, its source. Needed safeguards:

- **Depth limit** (default 3, a flag if needed) **and cycle detection**: resolve references in a
  dependency order computed once per run; a column on a cycle falls back to "left out" and the snapshot
  says so in `registry.txt`.
- **NULL** reference: hashes as NULL (as the id would), distinct from any parent hash.
- **Dangling** id (no parent row; possible without a declared key, or while a load is in flight): hashes
  as a fixed marker string, `dangling`, never as the id. The snapshot counts them per column and prints
  the count, because a dangling id is itself something a QA person wants to know.

### Direct references, in SQL

A direct reference is `column: schema.table.key_column`. The tool hashes the target with *the target
table's own rules* (its churn columns left out, its own references replaced in turn) and puts that
hash where the id was. For `gffs_psg_id` the generated query is a CTE of parent hashes and a left join:

```sql
WITH ref_psg AS (
  SELECT psg_id AS k,
         md5(ROW(psg_term_zdb_id, psg_mrkr_zdb_id, /* ... the target's meaningful columns ... */)::text) AS h
  FROM public.phenotype_observation_generated
)
SELECT t.*,
       md5(ROW(t.gffs_geno_zdb_id, t.gffs_fig_zdb_id, /* ... the child's meaningful columns ... */
               CASE WHEN t.gffs_psg_id IS NULL THEN NULL
                    ELSE COALESCE(ref_psg.h, 'dangling') END)::text) AS real_hash
FROM public.genotype_figure_fast_search t
LEFT JOIN ref_psg ON ref_psg.k = t.gffs_psg_id
```

- **NULL** stays NULL, distinct from any hash.
- **Dangling**: no parent row, so the join gives NULL and the id is not NULL; it hashes as the fixed
  string `dangling`, never as the id, and the snapshot counts these per column.
- The target column must be unique (a primary key or unique index, checked in `pg_index`); otherwise
  the join would multiply child rows, and the tool refuses with the column named.
- Two parent rows with identical meaningful content hash the same, so children pointing at either
  count as the same; the multiset comparison keeps the counts right.

### References through a lookup table (`resolvers`)

Some ZFIN columns hold a ZDB id of *any* object type: `record_attribution.recattrib_data_zdb_id` and
`zdb_active_data.zactvd_zdb_id` can name a gene, a publication, a db_link, and so on (72 types occur in
`record_attribution`; `zdb_object_type` lists 124). There is no one target table. The type is in the id
itself (`ZDB-DBLINK-...`), and `zdb_object_type` says which table and column hold that type's ids. A
named resolver describes this once, at the top level of the rules file, and a reference uses it with
`via`:

```yaml
resolvers:
  zfin-object:
    lookup: public.zdb_object_type      # the table that maps a type to its home table and key column
    pattern: '^ZDB-([A-Z]+)-'           # the first group of the id is the type
    key: zobjtype_name                  # lookup column holding the type
    table: zobjtype_home_table          # lookup column holding the home table
    column: zobjtype_home_zdb_id_column # lookup column holding the home table's key column

tables:
  public.record_attribution:
    references:
      recattrib_data_zdb_id: {via: zfin-object}
  public.zdb_active_data:
    references:
      zactvd_zdb_id: {via: zfin-object}
```

At snapshot time the tool reads the lookup table once into a map `type -> (table, key column)`
(checking that every table and column named exists and is a plain identifier), then generates **one
left join per type that qualifies** (next section). For DBLINK, which is the only type that qualifies
in ZFIN today:

```sql
WITH ref_dblink AS (
  SELECT dblink_zdb_id AS k,
         md5(ROW(dblink_linked_recid, dblink_acc_num, /* ... db_link's meaningful columns; its
                  dblink_zdb_id and dblink_info are excluded by its own rules ... */)::text) AS h
  FROM public.db_link
)
SELECT md5(ROW(t.recattrib_pub_zdb_id, /* ... the other meaningful columns ... */
               CASE substring(t.recattrib_data_zdb_id from '^ZDB-([A-Z]+)-')
                    WHEN 'DBLINK' THEN COALESCE(ref_dblink.h, 'dangling')
                    ELSE t.recattrib_data_zdb_id            -- types that do not qualify stay plain ids
               END)::text) AS real_hash
FROM public.record_attribution t
LEFT JOIN ref_dblink ON ref_dblink.k = t.recattrib_data_zdb_id
```

An id that does not match the pattern, or whose type is not in the lookup, hashes as itself and is
counted ("unmatched"); on this stack 7,679 of `record_attribution`'s 4.16 M rows do not match the
pattern. A type that qualifies but has no parent row is `dangling`, as above (none on this stack:
every DBLINK id in `record_attribution` exists in `db_link`).

### Resolve only when the target's key churns

Replacing every id by its target's hash would be 72 joins on a 4 M-row table for no gain: a GENE's
`ZDB-GENE-...` id is the same in every load, and is already what identifies the gene. A reference is
resolved only when **the target table's rules exclude the key column**: that is when the id is
re-created by each load and so cannot be compared. `db_link` excludes `dblink_zdb_id`
(`registries/zfin.yaml`), so DBLINK qualifies; GENE (`marker.mrkr_zdb_id`) and PUB
(`publication.zdb_id`) do not, and stay plain ids. The decision uses the effective rules, so a change
to a table's rules (or, later, the catalog rules) changes what is resolved, and the snapshot records
the resolved set with its rules.

An optional per-reference override, for when the default is wrong:

```yaml
      recattrib_data_zdb_id: {via: zfin-object, resolve: never}    # always keep the plain id
      zactvd_zdb_id:         {via: zfin-object, resolve: always}   # resolve every type, even stable keys
```

`resolve: always | never | auto`; `auto` (the default) is the rule above.

### What `rules` shows

For a resolved reference the listing says so, and why, so a surprising hash can be traced:

```
public.record_attribution
  recattrib_data_zdb_id  reference via zfin-object; resolves DBLINK (key churns: db_link.dblink_zdb_id excluded)
```

and, when types do not qualify: `... ; keeps GENE, PUB and 69 more as ids (key stable)`. A direct
reference reads `reference -> public.phenotype_observation_generated.psg_id; resolved`.

### Cost on ZFIN's sizes (this stack)

`record_attribution` has 4,161,782 rows and `zdb_active_data` 7,033,236; `db_link` 1,270,825.

| type in `record_attribution.recattrib_data_zdb_id` | rows |
|---|---|
| DBLINK | 1,235,209 |
| GENE | 400,991 |
| ALT | 256,834 |
| MRKRGOEV | 256,756 |
| MREL | 222,561 |
| FIG | 211,377 |
| XPAT | 203,585 |
| ... 65 more types | |

and in `zdb_active_data.zactvd_zdb_id`: DBLINK 1,270,825, CUR 965,625, DALIAS 844,632, TERMREL
586,205, TERM 315,798, MRKRGOEV 256,756, NOMEN 237,699, MREL 235,411, and so on.

- **Default (`auto`)**: only DBLINK qualifies, so one join per table: a hash of 1.27 M `db_link` rows
  (the same rows its own snapshot already reads) joined to 1.24 M rows of `record_attribution` and
  1.27 M of `zdb_active_data`. A hash join of that size is seconds to a few tens of seconds, plus an
  md5 per parent row. The children are already read and sorted today. Not measured; to be measured.
- **`resolve: always`**: 72 (and for `zdb_active_data` more) CTEs and joins on multi-million-row
  tables, each parent table hashed in full: the big ones are `marker`, `term`, `fish`, `genotype`.
  Expect a multiple of the default and a much larger plan; that is why it is an override and not
  the default.
- **A decision to make.** `record_attribution`'s and `zdb_active_data`'s hashes then depend on
  `db_link`'s *content*. A legitimate change to a db_link row (a corrected accession) shows as a
  change in every row that points at it, in two more tables: the "explained by referenced rows"
  reporting in section 5 is needed for this to be readable. Weigh that before building it.

## 3. Mode

A flag `--references=id|content`, default `id` (today's behaviour). It is recorded in a mode file
next to `mode.txt` and `registry.txt`, and `compare` refuses mismatched snapshots, as for the other
two. `content` implies the `same-db` columns count (they are no longer noise), so in that mode
`--across-databases` is rejected as meaningless.

When to use which:

- **content** is correct both within one database and across databases, and catches a row
  re-pointed to a different statement even across stacks. It could make `same-db` /
  `--across-databases` unnecessary.
- **id** does not ripple: if a parent row's content changes legitimately, `content` reports
  every child of it as changed too (a renamed phenotype term makes thousands of ptfs rows "differ").
  The report must show that as one cause, see section 5.
- **id** also catches a re-point between two parents with identical content (two statements that hash
  the same), which `content` cannot see. Within one database that is a real, if rare, difference.

Likely rule of thumb: `id` for before / after on one database, `content` between databases.

## 4. Cost

For ZFIN: `pheno_term_fast_search` 4.33 M rows, `phenotype_observation_generated` 281 k rows,
`phenotype_source_generated` 115 k, `genotype_figure_fast_search` 187 k.

- **In SQL (recommended first).** The `ColumnSql` seam produces, for a reference column, a scalar
  expression; the simplest is a join: `LEFT JOIN (SELECT psg_id, <parent real hash expr> AS h FROM
  phenotype_observation_generated) p ON p.psg_id = t.ptfs_psg_id` in the snapshot query, with `p.h`
  in the ROW(). PostgreSQL hash-joins a 281 k-row parent in a second or two; the 4.3 M-row child side is
  already read and sorted today. Expect the ptfs snapshot to rise by a join plus one md5 per parent
  row, probably tens of percent on that table, a small share of a full run (which is dominated by the
  largest tables; the whole database took about 15 minutes with hashes). Recursion adds one join per
  level. This needs the query to alias the table (`FROM t`), which the real-hash expression does not
  today; the seam is where that changes. To be measured, not assumed.
- **In the JVM** (a map psg_id -> hash, about 281 k entries, tens of MB) would force the rows through
  the JVM instead of COPY streaming, and loses the "memory does not grow with table size" property for
  big children. Not recommended.
- The raw `content_hash` / `md5` files are unchanged (they hash the row as stored); only the real
  hash changes, so exact `rows_added` / `rows_removed` keep working.

## 5. Explaining a difference

Today a changed real hash is a bare hash. In `content` mode the report should say why:

- Per table, add `changed_via` to `comparison.csv`: for each reference column, how many of the real
  changes are explained by the referenced row's hash changing, e.g. `ptfs_psg_id -> public.phenotype_observation_generated: 412 rows`.
- In the row files (`added.tsv` / `removed.tsv`), the snapshot's `rows/` file already carries every
  column; in content mode it would also carry `<column>__ref_hash` for each replaced column, so a QA
  person can see two rows with the same term but different statement hashes, and look the statement up.
- The verdict stays one line: "content changed in N tables" can add "(M explained by referenced rows
  changing: public.phenotype_observation_generated)" so a parent change is not read as N independent
  problems.
- Dangling ids are listed per column with a few examples.

## Open question (from the developer)

The tool should stay easy for a third party to run and understand. Hashing by reference removes a flag
and a concept, which could make it simpler to use; but "why does this row differ?" now depends on
another table. Section 5 is the answer to that, and should be built with the feature, not after it.

## Suggested order of work

1. Reference discovery (catalog + `references` lines) with a `churn-columns --references` listing,
   no hashing change. Reviewable on its own, and shows what would be replaced.
2. The `ColumnSql` implementation for one level, behind `--references=content`, mode recorded,
   compare refuses a mismatch.
3. Recursion with depth limit, cycle and dangling handling.
4. `changed_via` and the `__ref_hash` columns.
5. Measure the #2146 tables (ptfs, gffs) against `id` mode; decide whether `content` becomes the default.

## As built (0.3.0)

- **Flags:** `snapshot --references id|content` (default `id`, today's result) and `--reference-depth N`
  (default 3). `rules --references content` shows what would be resolved and why. `--references=content`
  with `--across-databases` is refused (content mode is right across databases already; the same-db
  columns that are references need no special case). The mode is recorded in `rules.tsv` (`# references=`)
  and `registry.txt`; `compare` refuses two snapshots taken in different modes.
- **What is a reference:** the rules file's `references:` entries (a `schema.table.column`, or `{to:, via:,
  resolve:}`), and single-column foreign keys from the catalog. An entry in the rules file wins over the
  foreign key of the same column, so for #2146's foreign keys on `gffs_psg_id` / `gffs_pg_id` the two agree
  and the entries in `zfin.yaml` are harmless duplicates; before the keys exist the entries alone work.
  Both cases are covered by a test (the declared entry and the foreign key resolve to one reference).
- **When it is resolved** (`resolve: auto`): the target table's own rules exclude its key column
  (`key churns`). A stable key (a text ZDB id, the common case) stays a plain id. `resolve: always` forces
  it, `never` turns a catalog foreign key off. With a resolver each type is decided separately: on this
  stack only DBLINK qualifies, so `record_attribution.recattrib_data_zdb_id` resolves DBLINK and keeps 123
  other types as ids. The target column must be unique (primary key or unique index), else the snapshot
  stops and names it (a catalog foreign key is unique by construction).
- **In SQL:** one CTE per target (`SELECT key AS k, <parent real hash> AS h FROM parent`), a left join per
  reference, a NULL stays NULL, a dangling id hashes as `dangling`. The parent's hash is computed the same way
  as its own real hash, recursively; a cycle or the depth limit leaves a reference as an id and is noted in
  `references.tsv` and on the console. The raw `content_hash` and the plain-id hashes are untouched.
- **Files:** `references.tsv` (per resolved column: source, what it resolves, dangling count, unmatched
  count, target tables), and `rows/<t>.rows.tsv` gains `<column>__ref_hash` columns with the value each
  resolved reference contributed.
- **Explaining a change:** `comparison.csv` has a `changed_via` column: for a table whose content changed,
  each resolved reference whose target table also changed, as `column -> table`; the verdict says
  `[may follow from changed rows it references: ...]`. This is **table level**: it says the parent changed,
  not which parent row; the row-level view is the `__ref_hash` column of the row files.
- **Cost on this stack** (one run each, JVM max RSS in brackets): `genotype_figure_fast_search` 187 k rows
  2.6 s -> 6.8 s (92 MB); `record_attribution` 4.16 M rows 53 s -> 89 s (357 MB), with the db_link join;
  `pheno_term_fast_search` 4.33 M rows 55 s -> 45 s (370 MB; the join is cheap, the difference is noise).
  Memory does not grow with table size: the parent hashes live in PostgreSQL.
- **`record_attribution` unmatched:** 49,803 ids do not match the resolver's pattern or name a type that
  `zdb_object_type` does not know; they hash as themselves and are counted (0 dangling).
- **Not done:** composite references; resolving through a view; `changed_via` per row.

## After review (018)

- `--reference-depth N` is **N hops** (0 follows nothing; negatives are refused). It was off by one: 3 followed 4.
- A parent's CTE is shared between two paths only when the table, key, depth and the tables above it are the
  same. Sharing by table and key alone made a hash depend on which column the planner met first.
- A resolved column's signature in `rules.tsv` includes the parent's effective signature (its key when it
  declares one, else its contributing columns), recursively: `parent rules <hash>` in the column's description.
  Changing the parent's rules makes the child "not compared" too, instead of changing every child row silently.
- The resolver's `CASE` casts to text (integer columns work). Its pattern is checked by PostgreSQL when the
  lookup is read; Java-only syntax (named groups, `\p{..}`, possessive quantifiers) is refused at load.
- A row whose columns are unchanged but whose referenced row changed is a change in `compare` (it was looked at
  only through the raw row hash).
- Without `--catalog` only declared `references:` count; foreign keys are read only with `--catalog`.
