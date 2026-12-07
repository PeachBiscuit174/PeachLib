package de.peachbiscuit174.peachlib.data.structured;

import com.zaxxer.hikari.HikariConfig;
import de.peachbiscuit174.peachlib.api.data.structured.*;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** SQLite implementation of the structured SQL adapter, backed by one small Hikari pool. */
public final class SqliteStorageAdapter extends AbstractSqlStorageAdapter {
    private final Path databaseFile;
    private final boolean foreignKeys;

    /** Opens or creates the SQLite database at the supplied file path. */
    public SqliteStorageAdapter(@NotNull Path databaseFile) { this(databaseFile, false); }
    /** Opens or creates the SQLite database and optionally enables foreign-key enforcement. */
    public SqliteStorageAdapter(@NotNull Path databaseFile, boolean foreignKeys) {
        super(config(Objects.requireNonNull(databaseFile, "databaseFile")));
        this.databaseFile = databaseFile.toAbsolutePath().normalize(); this.foreignKeys = foreignKeys;
    }
    private static HikariConfig config(Path file) {
        HikariConfig config=new HikariConfig(); config.setPoolName("PeachLib-SQLite-"+Integer.toHexString(file.hashCode()));
        config.setJdbcUrl("jdbc:sqlite:"+file.toAbsolutePath().normalize()); config.setMaximumPoolSize(1); config.setMinimumIdle(1);
        config.setConnectionTimeout(10000); config.setInitializationFailTimeout(10000); config.setAutoCommit(true);
        return config;
    }
    /** Returns the normalized SQLite file path. */ public @NotNull Path getDatabaseFile(){return databaseFile;}
    @Override protected @NotNull String quoteIdentifier(String identifier){return "\""+identifier.replace("\"","\"\"")+"\"";}
    @Override protected @NotNull String sqlType(ColumnDefinition c){if(c.isPrimaryKey()&&c.isAutoIncrement())return "INTEGER";return switch(c.getType().getKind()){case INT->"INT";case LONG->"INTEGER";case BOOLEAN->"BOOLEAN";case DOUBLE->"REAL";case VARCHAR->"VARCHAR("+c.getType().getMaxLength()+")";case TEXT->"TEXT";case LONGTEXT->"LONGTEXT";};}
    @Override protected @NotNull String createTableSuffix(){return "";}
    @Override protected void appendPagination(StringBuilder sql, QueryOptions options){if(options.getLimit()!=Integer.MAX_VALUE)sql.append(" LIMIT ?");else if(options.getOffset()>0)sql.append(" LIMIT -1");if(options.getOffset()>0)sql.append(" OFFSET ?");}
    @Override protected @NotNull String autoIncrementClause(ColumnDefinition column){return " PRIMARY KEY AUTOINCREMENT";}
    @Override protected @NotNull String upsertClause(TableSchematic schema, List<String> columns){
        String pk=quote(schema.getPrimaryKey().getName()); List<String> updates=columns.stream().filter(c->!c.equals(schema.getPrimaryKey().getName())).toList();
        if(updates.isEmpty())return " ON CONFLICT ("+pk+") DO NOTHING";
        return " ON CONFLICT ("+pk+") DO UPDATE SET "+String.join(", ",updates.stream().map(c->quote(c)+" = excluded."+quote(c)).toList());
    }
    @Override protected @NotNull List<ExistingColumn> readExistingColumns(Connection c,String table){
        List<ExistingColumn> columns=new ArrayList<>();
        try(Statement statement=c.createStatement();ResultSet tables=statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='"+table.replace("'","''")+"'")){
            if(!tables.next())return columns;
        }catch(SQLException e){throw new StructuredDataException("Could not inspect SQLite table",e);}
        try(Statement s=c.createStatement();ResultSet rs=s.executeQuery("PRAGMA table_info("+quote(table)+")")){
            while(rs.next()){
                String name=rs.getString("name"), type=rs.getString("type").toUpperCase(java.util.Locale.ROOT);
                ColumnType<?> mapped=type.contains("REAL")||type.contains("DOUBLE")?ColumnType.DOUBLE:type.matches("VARCHAR\\s*\\(.*")?ColumnType.VARCHAR(parseLength(type)):type.contains("LONGTEXT")?ColumnType.LONGTEXT:type.contains("INT")?ColumnType.LONG:ColumnType.TEXT;
                boolean pk=rs.getInt("pk")!=0; boolean auto=pk && type.contains("INT") && isSqliteAutoincrement(c,table,name);
                columns.add(new ExistingColumn(name,mapped,rs.getInt("notnull")==0,pk,auto));
            }
        }catch(SQLException e){throw new StructuredDataException("Could not inspect SQLite columns",e);}
        return columns;
    }
    private static int parseLength(String declaration){try{return Math.max(1,Math.min(ColumnType.MAX_VARCHAR_LENGTH,Integer.parseInt(declaration.replaceAll("[^0-9]",""))));}catch(RuntimeException e){return 1;}}
    private boolean isSqliteAutoincrement(Connection c,String table,String column)throws SQLException{
        try(Statement s=c.createStatement();ResultSet rs=s.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='"+table.replace("'","''")+"'")){
            return rs.next()&&rs.getString(1)!=null&&rs.getString(1).toUpperCase(java.util.Locale.ROOT).contains("AUTOINCREMENT");
        }
    }
    @Override protected void initialize(Connection c)throws SQLException{
        try(Statement s=c.createStatement()){s.execute("PRAGMA busy_timeout = 5000");s.execute("PRAGMA journal_mode = WAL");s.execute("PRAGMA foreign_keys = "+(foreignKeys?"ON":"OFF"));}
    }
}
