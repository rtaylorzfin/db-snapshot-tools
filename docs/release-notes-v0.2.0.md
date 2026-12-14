# v0.2.0

**Rules files are YAML now** (breaking).

- `--registry FILE` reads a YAML file (`version: 1`, then `tables:` with `exclude`, `include` and
  `same-db` column lists per table). ZFIN's bundled rules are `registries/zfin.yaml`, still chosen
  with `--registry zfin`.
- The old whitespace-separated TSV format is **no longer read**; a `.tsv` registry is refused with a
  pointer to the new format. Only ZFIN's bundled file used it. To convert a private one:
  `public.t  exclude  a,b` becomes `public.t:` with `exclude: [a, b]` under it.
- Parsing is strict (SnakeYAML 2.3, about 0.34 MB added to the jar): an unknown key or rule type, a
  wrong `version`, a tab, a duplicate key, a scalar where a list belongs, or a column under two rule
  types is an error with the file name and line. Nothing is guessed.
- The registry SHA recorded in `registry.txt` is now that of the YAML file. **Snapshots taken with
  v0.1.x are refused when compared with v0.2.0 ones** (the registry check sees different SHAs): retake
  the older snapshot with 0.2.0.

**ZFIN's rules:** `public.db_link` now leaves out `dblink_zdb_id` (re-created by every `main` load)
and `dblink_info` (embeds the load's timestamp). Rows that differ only in those two columns compare as
identical; provenance is covered by `record_attribution`. For every other table the hashes are the
same as v0.1.x.

**Docs:** design for resolving references (direct, and through a lookup table such as
`zdb_object_type`) in `docs/design-hash-referenced-row.md`. Design only; nothing built.

**The bundled rules are visible.**

- `registries` lists the rules files bundled in the jar (name, size, short SHA-256, first comment
  line); `registries show zfin` prints the bundled YAML exactly, comments included. Neither needs a
  database. Both are in `--help`.
- Each snapshot keeps a copy of the rules it used as `rules.yaml`, byte for byte (a one-line comment
  when taken without `--registry`), and `registry.txt` gains an `origin=` line (bundled, file or
  none).
- `snapshot` prints a `Rules:` line first, e.g. `Rules: zfin (bundled in the jar, sha256 47b139657868;
  see 'registries show zfin')`; `compare` prints one for each side, and when it refuses mismatched
  rules it names both snapshots' `rules.yaml` so they can be diffed.
- No change to hashing or comparison results.
