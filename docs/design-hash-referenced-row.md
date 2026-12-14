# Design: hash the referenced row instead of the id

Status: proposal, not built. Facts below are from ZFIN's database on a dev stack.
Companion: [design-catalog-rules.md](design-catalog-rules.md) (catalog-derived rules, per-table comparison).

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

**Undeclared references, from the registry.** `genotype_figure_fast_search` has foreign keys for
fig, morph, fish and geno but none for `gffs_psg_id` / `gffs_pg_id`. A new line type declares one:

```
public.genotype_figure_fast_search  references  gffs_psg_id  phenotype_observation_generated.psg_id
```

(the same shape could carry a second column after a space; a declared line wins over the catalog).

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
