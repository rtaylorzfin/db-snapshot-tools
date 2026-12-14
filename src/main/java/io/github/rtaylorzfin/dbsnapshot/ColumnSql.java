package io.github.rtaylorzfin.dbsnapshot;

/**
 * How a meaningful column enters the real hash. Today it is the column itself. This is the one
 * place a "hash the referenced row instead of the id" mode (see the README, Possible future work)
 * would plug in: for a column that references another table it would return a SQL expression
 * that looks up the parent row's real hash instead of the raw id. Nothing else in the hashing
 * code needs to know.
 */
@FunctionalInterface
interface ColumnSql {
    /** SQL for {@code column} of {@code schemaTable} ("schema.table"), valid inside {@code SELECT ... FROM <table>}. */
    String of(String schemaTable, String column);

    /** The column as it is stored. */
    ColumnSql PLAIN = (schemaTable, column) -> SnapshotRunner.ident(column);
}
