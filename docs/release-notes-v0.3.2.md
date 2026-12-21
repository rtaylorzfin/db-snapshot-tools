# db-snapshot-tools v0.3.2

Fixes to the bundled `zfin` rules. No code changes.

- **Rows that point at a `db_link` are compared by the link, not its id.** `db_link_assembly`, `one_to_one_accession`, `reference_protein` and `expression_experiment2` point at `db_link` by `ZDB-DBLINK-` id, which every `main` NCBI load re-creates. They have foreign keys in the database, but foreign keys only count with `--catalog`, and the rules did not declare them. So with `--references content`, a load that keeps its link ids (ZFIN-10368, #2147) showed every `db_link_assembly` row as lost and added (346,615 each way). They are now declared as references to `db_link`.
- **The assembly is content.** `db_link_assembly.dbla_a_pk_id`, `marker_assembly.ma_a_pk_id` and `foreign_db.fdb_assembly_id` point at the small, static `assembly` table, but the name rule for integer ids left them out. A row moved to another assembly went unnoticed, and `marker_assembly` compared only its genes. They are now included.

The rules' sha256 changes, so a snapshot taken with v0.3.1 cannot be compared with one taken with v0.3.2 for these tables (they show as "not compared"). Take both snapshots with the same version.

Tested on a scratch database: after every link was renumbered with the same content, v0.3.1 reported 1,000 of 1,000 `db_link_assembly` rows changed and v0.3.2 none. After 3 links and 2 genes moved to another assembly, v0.3.1 still reported all 1,000 `db_link_assembly` rows and missed the `marker_assembly` change; v0.3.2 reported exactly 3 and 2. On a full ZFIN database every reference resolves with 0 dangling ids.
