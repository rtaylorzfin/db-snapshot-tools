# Design: rules derived from the catalog, at snapshot time

Status: **built in 0.3.0** (the `rules` command, `--catalog` (opt-in; the design said opt-out as `--no-catalog`), `rules.tsv`, table-by-table comparison). Decisions made while building are in "As built" at the end. A companion to
[design-hash-referenced-row.md](design-hash-referenced-row.md), which it builds on (references,
`--references=content`). Facts are from ZFIN's database on a dev stack.

**Decision (developer):** derive the rules from the PostgreSQL catalog *at each snapshot*; do not
generate a rules file. The registry stays, but only for what the catalog cannot know.

## 1. Layered rules

Each layer can override the one before. The result is, per column, a role and the source of that role.

| Layer | Reads | Says |
|---|---|---|
| 1. name rules (today) | column name and type | `excluded`: date/time types; integer `id` / `*_id`; a sole integer primary key. Fallback for databases without good constraints. |
| 2. catalog, read fresh each snapshot | `pg_attribute.attidentity`, `pg_attrdef` (`nextval(...)` defaults), `pg_constraint` (`contype = 'f'`) | `excluded`: identity or `nextval` columns are generated surrogates. `reference`: a single-column foreign key, with its target `table(column)`. |
| 3. registry | the rules file | Only what cannot be derived: `same-db` (stability), `include` (natural keys), `exclude` (text load ids), `references` (undeclared references). |

Roles: `hashed`, `excluded`, `reference`. A reference is also hashed or excluded in `--references=id`
mode (as its layer 1-3 result says), and replaced by the parent's real hash in `--references=content`
mode, when it would otherwise be excluded (see the other design). The *source* is a string such as
`name rule: date/time`, `catalog: identity column`, `catalog: default nextval()`,
`catalog: FK -> phenotype_observation_generated(psg_id)`, `rules file line 7: same-db`.

**What the catalog does and does not add, measured on ZFIN:**

- 241 columns have a `nextval` default, none are identity columns. **All 241 are already caught by the
  name rules** (named `id` / `*_id`, or a sole primary key). So catalog surrogate detection changes
  nothing in ZFIN today; its value is for databases whose keys are named otherwise (`pk`, `serial_no`).
- About 710 single-column foreign keys in `public`. 86 are on integer columns, 81 of them named
  `*_id`, and 76 point at a parent whose key is itself a `nextval` column. **A naive "an FK is meaningful"
  rule would turn 81 currently excluded columns into hashed ones** and bring back noise. So an FK does
  *not* change a column's hashed/excluded status in id mode. It only marks the column as a reference,
  which `--references=content` can use. Whether a parent's ids are stable across loads is a property of
  the load process, not of the schema, and no catalog query can tell.
- 88 integer `*_id` columns are neither generated nor foreign keys. These are the name rules' pure
  guesses (the `etfs_xpatres_pk_id`, `eg_acc_num` kind), and are where the registry earns its place.
- No multi-column FKs, no partitioned tables, one inheritance link, 12 views in `public`.

### What `zfin.yaml` becomes, line by line

| Today's line | Why it exists | Id mode (default) | Content mode |
|---|---|---|---|
| `sequence_feature_chromosome_location_generated: include: [sfclg_fdb_db_id]` | FK to the static lookup `foreign_db`, so the id is stable | **stays**: stability is not derivable | **goes**: a declared FK, replaced by `foreign_db`'s content |
| `pheno_term_fast_search: same-db: [ptfs_psg_id]` | stable within one database only | **stays** (needed for `--across-databases`) | **goes**: declared FK `ptfs_psg_id -> phenotype_observation_generated(psg_id)`, replaced by the statement's content |
| `expression_term_fast_search: include: [etfs_xpatres_pk_id]` | curated, so stable; **no FK declared** | **stays** | stays, or becomes `references etfs_xpatres_pk_id expression_result2.xpatres_pk_id` |
| `entrez_gene: include: [eg_acc_num]` | the sole integer PK is a natural key (NCBI Gene ID) | **stays**: a natural key is not derivable | stays |
| (none) `genotype_figure_fast_search` | `gffs_psg_id`, `gffs_pg_id` are excluded by the name rule and have no FK | none | **a new entry** with `references: {gffs_psg_id: public.phenotype_observation_generated.psg_id, gffs_pg_id: public.phenotype_source_generated.pg_id}` |

Honest summary: ZFIN's file does **not** shrink much. In id mode it is unchanged; in content mode two entries
go and one comes in (`gffs`, two references). `db_link` (0.2.0) is a fourth kind: its two excluded
text columns are load noise no catalog can know. What remains is exactly what the catalog cannot know: stability, natural keys and
undeclared references. The gains are elsewhere: the file stops needing a line each time a FK is added;
the name guesses become checkable (section 2); and another database needs no ZFIN-style file at all.

## 2. `rules`: show the effective rules and where each came from

A new subcommand, the successor of `churn-columns`. It connects, derives, and prints, per table:

```
public.pheno_term_fast_search
  ptfs_pk_id         excluded   catalog: default nextval()
  ptfs_psg_id        reference  catalog: FK -> phenotype_observation_generated(psg_id); hashed as id (rules file line 7: same-db)
  ptfs_created_date  excluded   name rule: date/time
  ptfs_tag           hashed
```

- `rules [--tables ...] [--schemas ...] [--registry SPEC] [--references=id|content] [--across-databases]
  [--no-catalog]`: the same settings as `snapshot`, so what it prints is what a snapshot would use.
- `--format registry` writes the effective rules as a YAML rules file (`exclude` / `include` /
  `references` entries), so a set of rules can be frozen if someone needs to (a reproducible old run, or
  a database where the catalog is unreadable). A by-product, not the workflow.
- `--check` (small, useful): lists the 88-style cases, integer `*_id` columns that are neither generated
  nor foreign keys, for the maintainer to confirm with a registry line.
- **`churn-columns` stays as an alias for one release**: `churn-columns` = `rules --format pipe`, the
  current `schema|table|excluded|meaningful` output, with a deprecation line on stderr; then it goes.

## 3. `--no-catalog` (as built: reversed, the catalog layer is opt-in `--catalog`)

*Built the other way round: the developer decided that the catalog layer is opt-in, so defaults give 0.2's
results everywhere. Read "off" below as the default and "on" as `--catalog`.*

Turns layer 2 off: name rules plus the registry only, exactly today's behaviour. Uses: comparing with
snapshots taken before the catalog layer existed (the rules are then comparable, section 5);
databases whose constraints are missing or wrong; checking that a result does not depend on the
catalog. Recorded in the snapshot as `catalog=off`; `--references=content` with `--no-catalog` is an
error (there are no references to follow, other than registry `references` lines; allow those, and
say so in the message).

## 4. Record the rules each table actually used

Catalog-derived rules depend on the database: a PR that adds a foreign key or an identity column derives
different rules than its base, and that is a finding in itself. So a snapshot keeps the rules, not just
the registry's hash. New file `rules.tsv` in the snapshot directory (a machine-written snapshot file, not a rules file; tab-separated, one line per column):

```
schema.table    column    role        source                                           target
public.ptfs     ptfs_psg_id  reference  catalog: FK; id (rules file line 7: same-db)       public.phenotype_observation_generated.psg_id
```

plus a header with `catalog=on|off`, `references=id|content`, `mode`, the registry name and SHA-256.
`registry.txt` and `mode.txt` stay (or fold into the header; one place is better). `summary.csv` keeps
its columns, including `excluded_cols`. Size: one line per column, about 8,000 lines for ZFIN, trivial.

## 5. Compare table by table

Today `compare` refuses two snapshots whose registry SHA or mode differ, because their real hashes
leave out different columns. With rules per table, most such differences are local: a PR that adds a
foreign key changes the rules of one table, not of 566.

- Compute a **rules signature** per table (hash of its sorted `column role target` lines; the
  *source* text is not part of it, so reaching the same rule by another route is not a difference).
- **Same signature:** compared as today.
- **Different signature for a table:** that table is *not compared*. The report says why, from
  `rules.tsv`: `rules differ: ptfs_psg_id is a reference in after, not in before`. It contributes **no
  verdict** (not "no change", not "changed"): its real-churn columns are blank, and the verdict gets a
  clause `not compared (rules differ) in 1 table: public.pheno_term_fast_search`. Under
  `--expect-no-content-change` this counts like "could not be determined": exit 1. The other tables are
  compared normally.
- **Still refused for the whole comparison** (they change how every table is read): `mode`
  (`same-db` / `across-databases`), `--references`, and `catalog=on|off` (a mismatch would put every
  table into "rules differ", which is noise, not information).
- **Replacing the registry-SHA refusal.** The SHA is still recorded, and printed when the two differ
  ("registries differ: N tables have different rules because of it"), but it no longer refuses: the
  per-table signature is the precise form of the same check, and it ignores registry changes that touch
  nothing in this comparison. This is a loosening: a registry edit that changes a table now shows up as
  that table being not compared rather than as a refusal, so the verdict must make un-compared tables
  loud (above). **Snapshots without `rules.tsv`** (jar 0.1.x) fall back to the whole-registry behaviour
  of today, so old and new snapshots still compare when their registries match.

## 6. Cost and risks

- **Catalog queries per snapshot:** the column query already reads `pg_attribute`; add `attidentity`
  and a join to `pg_attrdef` (same query), and one scan of `pg_constraint` for FKs. Three catalog
  reads, milliseconds, once per run. No per-row cost; the content-mode cost is in the other design.
- **Multi-column FKs:** none in ZFIN, but they exist elsewhere. Version 1: report the columns as part of
  a `reference (composite)`, change nothing about their hashed/excluded status, and print them in
  `rules` so they are visible. Later: hash the parent lookup as a tuple.
- **FKs to tables outside `--tables`, or in another schema:** `--tables` limits which tables are
  *snapshotted*, not which are *read*. Content mode needs the parent's rules and rows even when the
  parent is not in `--tables`; derive the parent's rules regardless. If the parent is not readable
  (permissions), the column falls back to the layer 1-3 result and `rules` says why.
- **Partitioned and inherited tables:** the tool lists `relkind = 'r'`, so partitions appear as tables
  and the partitioned parent (`'p'`) does not. FKs declared on a partitioned parent are copied to each
  partition (`conparentid <> 0`); take each partition's own. Constraints are not inherited by
  `INHERITS` children (ZFIN has one such link), while column defaults are, so a child can have a
  `nextval` column without the FK; report what the child has. No partitions in ZFIN today.
- **Views:** carry no constraints or defaults, and are not snapshotted; a view is never a reference
  target (a FK cannot point at one). 12 views in `public`; nothing to do.
- **`NOT VALID` or disabled-trigger FKs** (constraints that may be violated): still declared, so
  derived; dangling ids are handled by the content-mode design.
- **Drift:** the rules now change when the database does. That is the point, and section 4-5 make it
  visible instead of silent; the cost is that a schema change can make a table "not compared" in a
  comparison that used to refuse nothing. Better loud than a wrong "no change".
- **Wrong derivation:** an FK to a parent whose ids *are* unstable is exactly the ptfs case; the catalog
  marks it a reference and the registry's `same-db` says it is unstable. If neither is there the column is
  as excluded/hashed as its name says, as today.

## Suggested order of work

1. `rules` (read-only: derivation, sources, `--format registry`, `churn-columns` as an alias). Reviewable
   without touching any hash.
2. Record `rules.tsv` in snapshots; per-table signatures in `compare`; the "not compared" wording and
   `--expect-no-content-change` behaviour; the SHA no longer refuses (fallback for old snapshots).
3. `--no-catalog`, then `--references=content` on top (the other design).

## As built (0.3.0)

- **Layers and sources:** `ChurnRules.decide` applies the name rules, then the catalog (identity columns and
  `nextval()` defaults, read in the same query as the columns), then the rules file. The source string is
  `name rule: date/time | integer id | sole integer primary key`, `catalog: identity column | default
  nextval()`, `rules file: exclude | include | same-db (...)` or `default: hashed`. A generated column that a
  name rule already excludes keeps the name rule's source, so ZFIN's 241 `nextval` columns read as before.
- **Opt-in:** the catalog layer is applied only with `--catalog` (decision after review: with it on by default a
  generated column the name rules miss, e.g. `CREATE TABLE t (seq serial, pk bigserial, txt text, PRIMARY KEY (pk, txt))`,
  would be excluded with default flags, which breaks "defaults do not change results" outside ZFIN).
  `rules --check` turns it on itself. `--references content` without `--catalog` counts only declared
  `references:` / `resolvers:` (foreign keys are ignored), so a content snapshot differs from an id one only
  in the references you declared; `zfin.yaml` declares `ptfs_psg_id` for this reason.
- **Identity on ZFIN, proved:** `rules --format pipe` over all 566 tables is identical with and without the
  catalog, so in ZFIN the catalog changes no excluded set and no hash. It matters for databases whose generated
  keys are named otherwise (`serial_no`); there `--catalog` excludes them.
- **Foreign keys** (single-column) mark a column as a reference and are listed by `rules`; in `--references=id`
  mode (the only mode so far) they change nothing. Composite foreign keys are not read yet.
- **`rules`:** `--format table|registry|pipe`, `--check`. `--format registry` writes YAML with `exclude`
  entries for columns excluded though the name rules would hash them (the catalog's too) and `include` entries
  for the reverse, plus `same-db`, `key`, `references` and `resolvers`, with names quoted; loaded, with or
  without `--catalog`, it reproduces the effective rules (round-trip tested). `--check` lists the integer
  `*_id` columns excluded only by name (90 on this stack, the design said 88; the count moves with the data).
  `churn-columns` forwards to `rules --format pipe` and prints a deprecation line on stderr.
- **`rules.tsv`** (header: `catalog`, `registry`, `registry_sha256`, `mode`; then `table column role source
  references`). `registry.txt` gains `catalog=on|off`.
- **Signature:** a table's rules signature is its column/role list (hashed or excluded). A reference target is
  *not* part of it while only `--references=id` exists, because then it cannot change a hash. (The design
  put it in; doing so would make every table that gains a foreign key "not compared" for no reason. When
  `--references=content` lands it enters the signature.)
- **Compare:** a registry-SHA difference no longer refuses when both snapshots have `rules.tsv`; it prints the
  line "The rules files differ ... a table whose rules differ is not compared". A table whose signature differs
  and whose raw content differs is **not compared**: `comparison.csv` has a new last column `not_compared` with
  the reason, the verdict says `not compared (rules differ) in N tables: t (rules differ: c is hashed in
  before, excluded in after)`, and `--expect-no-content-change` exits 1. A table whose raw content is identical
  is unchanged whatever its rules. Still refused for the whole comparison: mode, and the `catalog` setting.
  Snapshots without `rules.tsv` (0.1/0.2) keep the old whole-registry check.
