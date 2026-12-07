package de.peachbiscuit174.peachlib.data.structured;

import com.zaxxer.hikari.HikariConfig;
import de.peachbiscuit174.peachlib.api.data.structured.ColumnDefinition;
import de.peachbiscuit174.peachlib.api.data.structured.ColumnType;
import de.peachbiscuit174.peachlib.api.data.structured.StructuredDataException;
import de.peachbiscuit174.peachlib.api.data.structured.TableSchematic;
import de.peachbiscuit174.peachlib.api.managers.Credentials;
import org.jetbrains.annotations.NotNull;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** MySQL implementation using the project's shared {@link Credentials} value type. */
public class MySqlStorageAdapter extends AbstractSqlStorageAdapter {
    private final String database;
    /** Creates a MySQL pool using host, port, database, and user details from existing project credentials. */
    public MySqlStorageAdapter(@NotNull Credentials credentials) { super(config(credentials)); this.database=Objects.requireNonNull(credentials.database(),"database"); }
    private static HikariConfig config(Credentials credentials){
        Objects.requireNonNull(credentials,"credentials");
        if(credentials.host()==null||credentials.host().isBlank())throw new IllegalArgumentException("MySQL host is required");
        if(credentials.database()==null||credentials.database().isBlank())throw new IllegalArgumentException("MySQL database is required");
        int port=credentials.port()>0?credentials.port():3306;
        HikariConfig c=new HikariConfig();c.setPoolName("PeachLib-MySQL-"+Integer.toHexString(Objects.hash(credentials.host(),port,credentials.database())));
        c.setJdbcUrl("jdbc:mysql://"+credentials.host()+":"+port+"/"+credentials.database()+"?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&useSSL="+credentials.useSsl());
        c.setUsername(credentials.username());c.setPassword(credentials.password());c.setMaximumPoolSize(10);c.setMinimumIdle(1);c.setConnectionTimeout(10000);c.setInitializationFailTimeout(0);return c;
    }
    /** Returns the configured schema/database name. */ public @NotNull String getDatabase(){return database;}
    @Override protected @NotNull String quoteIdentifier(String identifier){return "`"+identifier.replace("`","``")+"`";}
    @Override protected @NotNull String sqlType(ColumnDefinition c){return switch(c.getType().getKind()){case INT->"INT";case LONG->"BIGINT";case DOUBLE->"DOUBLE";case BOOLEAN->"TINYINT(1)";case VARCHAR->"VARCHAR("+c.getType().getMaxLength()+")";case TEXT->"TEXT";case LONGTEXT->"LONGTEXT";};}
    @Override protected @NotNull String createTableSuffix(){return " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";}
    @Override protected @NotNull String autoIncrementClause(ColumnDefinition c){return " NOT NULL AUTO_INCREMENT PRIMARY KEY";}
    @Override protected @NotNull String upsertClause(TableSchematic schema, List<String> columns){
        List<String> updates=columns.stream().filter(c->!c.equals(schema.getPrimaryKey().getName())).toList();
        if(updates.isEmpty())return " ON DUPLICATE KEY UPDATE "+quoteIdentifier(schema.getPrimaryKey().getName())+" = VALUES("+quoteIdentifier(schema.getPrimaryKey().getName())+")";
        return " ON DUPLICATE KEY UPDATE "+String.join(", ",updates.stream().map(c->quoteIdentifier(c)+" = VALUES("+quoteIdentifier(c)+")").toList());
    }
    @Override protected @NotNull List<ExistingColumn> readExistingColumns(Connection c,String table){
        List<ExistingColumn> result=new ArrayList<>();
        try(var ps=c.prepareStatement("SELECT COLUMN_NAME, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, IS_NULLABLE, COLUMN_KEY, EXTRA FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION")){
            ps.setString(1,database);ps.setString(2,table);
            try(ResultSet rs=ps.executeQuery()) { while(rs.next()){
                String name=rs.getString("COLUMN_NAME"),type=rs.getString("DATA_TYPE").toLowerCase(java.util.Locale.ROOT);boolean pk="PRI".equals(rs.getString("COLUMN_KEY"));
                ColumnType<?> mapped=switch(type){case "tinyint"->ColumnType.BOOLEAN;case "int", "integer", "smallint", "mediumint"->ColumnType.INT;case "bigint"->ColumnType.LONG;case "float", "double", "decimal"->ColumnType.DOUBLE;case "varchar", "char"->ColumnType.VARCHAR(Math.max(1,Math.min(ColumnType.MAX_VARCHAR_LENGTH,rs.getInt("CHARACTER_MAXIMUM_LENGTH"))));case "longtext", "mediumtext"->ColumnType.LONGTEXT;default->ColumnType.TEXT;};
                result.add(new ExistingColumn(name,mapped,"YES".equalsIgnoreCase(rs.getString("IS_NULLABLE")),pk,rs.getString("EXTRA").toLowerCase(java.util.Locale.ROOT).contains("auto_increment")));
            }}
        }catch(SQLException e){throw new StructuredDataException("Could not inspect MySQL columns",e);}
        return result;
    }
}
