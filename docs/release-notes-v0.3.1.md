# v0.3.1

A small rules release: two tables are added to ZFIN's bundled rules (`--registry zfin`), so they no longer
have to be appended by hand.

- **`public.db_link_assembly`:** `dbla_a_pk_id` (the assembly a row names) counts as content, although it is an
  integer `*_id` the auto rules would drop. `dbla_dblink_zdb_id` is declared as a reference to
  `public.db_link.dblink_zdb_id`, so with `--references content` a re-created link is not a row lost and
  another added.
- **`public.marker_assembly`:** `ma_a_pk_id` counts as content.

Nothing else changes: the code is the same as 0.3.0.

## Retake old snapshots first
The bundled rules' SHA changed. A snapshot taken with 0.3.0's bundled rules and one taken with 0.3.1's differ in
the roles of `dbla_a_pk_id` and `ma_a_pk_id`, so `compare` reports those two tables as "not compared (rules
differ)" whenever their rows differ (tables whose rows are identical are still unchanged, and every other
table is compared as before). Retake the older side with 0.3.1 before comparing these two tables.
