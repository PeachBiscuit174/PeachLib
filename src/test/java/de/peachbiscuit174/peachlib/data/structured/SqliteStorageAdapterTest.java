package de.peachbiscuit174.peachlib.data.structured;

import de.peachbiscuit174.peachlib.api.data.structured.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SqliteStorageAdapterTest {
    @TempDir Path temp;
    private static final TableSchematic BASE = TableSchematic.builder("users")
            .column("id", ColumnType.LONG).primaryKey().autoIncrement()
            .column("name", ColumnType.VARCHAR(64)).build();
    private static TableSchematic withAge() {
        return TableSchematic.builder("users").column("id", ColumnType.LONG).primaryKey().autoIncrement()
                .column("name", ColumnType.VARCHAR(64)).column("age", ColumnType.INT).nullable().build();
    }
    private SqliteStorageAdapter adapter() { return new SqliteStorageAdapter(temp.resolve("structured.db")); }

    @Test void schemaCrudFiltersBatchAndTransactions() {
        try (SqliteStorageAdapter adapter=adapter()) {
            adapter.ensureTable(BASE); adapter.ensureTable(withAge());
            Row inserted=adapter.insert(withAge(), RowValues.of(withAge()).set("name","Peach").set("age",12));
            long id=inserted.get("id"); assertEquals("Peach",adapter.get(withAge(),id).get("name"));
            adapter.set(withAge(),RowValues.of(withAge()).set("id",id).set("name","Updated").set("age",14));
            assertEquals("Updated",adapter.get(withAge(),id).get("name"));
            assertEquals(1,adapter.update(withAge(), Filter.eq("name","Updated"),RowValues.of(withAge()).set("age",15)));
            assertEquals(Integer.valueOf(15),adapter.get(withAge(),id).get("age",ColumnType.INT));
            assertEquals(1,adapter.count(withAge(),Filter.and(Filter.greaterThan("age",10),Filter.like("name","Up%"))));
            assertTrue(adapter.exists(withAge(),Filter.in("id",List.of(id))));
            assertEquals(1,adapter.query(withAge(),Filter.all(),QueryOptions.builder().orderBy("id",QueryOptions.Direction.DESC).limit(1).build()).size());
            assertEquals(1,adapter.insertAll(withAge(),List.of(RowValues.of(withAge()).set("name","Second").set("age",20))).size());
            TransactionResult failed=adapter.transaction(withAge(),tx->{tx.insert(RowValues.of(withAge()).set("name","Rollback").set("age",30));throw new IllegalStateException("rollback");});
            assertFalse(failed.success()); assertEquals(2,adapter.count(withAge(),Filter.all()));
            assertTrue(adapter.delete(withAge(),id)); assertEquals(1,adapter.delete(withAge(),Filter.eq("name","Second")));
        }
    }

    @Test void schemaMismatchIsReportedAndCloseIsIdempotent() {
        SqliteStorageAdapter adapter=adapter();
        adapter.ensureTable(BASE);
        TableSchematic incompatible=TableSchematic.builder("users").column("id",ColumnType.LONG).primaryKey().autoIncrement()
                .column("name",ColumnType.INT).build();
        assertThrows(SchemaMismatchException.class,()->adapter.ensureTable(incompatible));
        adapter.close();adapter.close();
    }
}
