package de.peachbiscuit174.peachlib.data.structured;

import de.peachbiscuit174.peachlib.api.data.structured.ColumnType;
import de.peachbiscuit174.peachlib.api.data.structured.Filter;
import de.peachbiscuit174.peachlib.api.data.structured.TableSchematic;
import de.peachbiscuit174.peachlib.api.managers.Credentials;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MySqlSqlGenerationTest {
    @Test void mysqlUpsertAndQuotingAreDialectSpecificAndIdentifierSafe() {
        Credentials credentials=new Credentials("127.0.0.1",3306,"unused","user","password",false);
        TestAdapter adapter=new TestAdapter(credentials);
        TableSchematic schema=TableSchematic.builder("users").column("id", ColumnType.LONG).primaryKey().autoIncrement()
                .column("name",ColumnType.VARCHAR(64)).build();
        assertEquals("`users`",adapter.quoteName("users"));
        assertThrows(IllegalArgumentException.class,()->adapter.quoteName("users; DROP TABLE users"));
        assertTrue(adapter.create(schema).contains("BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY"));
        assertTrue(adapter.upsert(schema,List.of("id","name")).contains("ON DUPLICATE KEY UPDATE `name` = VALUES(`name`)"));
        assertEquals("`name` = ?",adapter.filter(schema, Filter.eq("name","Peach")));
        adapter.close();
    }
    private static final class TestAdapter extends MySqlStorageAdapter {
        TestAdapter(Credentials credentials){super(credentials);}
        String quoteName(String name){return quote(name);}
        String create(TableSchematic s){return createSql(s);}
        String upsert(TableSchematic s,List<String> c){return upsertClause(s,c);}
        String filter(TableSchematic s,Filter f){return sqlForFilter(s,f);}
    }
}
