package de.peachbiscuit174.peachlib.data.structured;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import de.peachbiscuit174.peachlib.api.data.structured.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Shared JDBC implementation for structured SQL storage. Identifiers are accepted only
 * from validated schematics and are quoted by the concrete dialect; all data values are
 * transmitted through prepared-statement parameters. Each public operation borrows a
 * connection from this adapter's private pool, while a transaction pins one connection
 * for the complete callback and rolls it back on every callback or JDBC failure.
 * Subclasses provide only dialect-specific metadata, DDL, upsert, type, quoting, and
 * connection configuration behavior.
 */
public abstract class AbstractSqlStorageAdapter implements StructuredStorageAdapter {
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
    private final HikariDataSource dataSource;
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Creates a private Hikari pool using the supplied JDBC configuration. */
    protected AbstractSqlStorageAdapter(@NotNull HikariConfig config) {
        Objects.requireNonNull(config, "config");
        config.setRegisterMbeans(false);
        this.dataSource = new HikariDataSource(config);
    }

    /** Returns backend-quoted identifier text after enforcing the library identifier grammar. */
    protected abstract @NotNull String quoteIdentifier(@NotNull String identifier);
    /** Returns the backend declaration for a schematic column. */
    protected abstract @NotNull String sqlType(@NotNull ColumnDefinition column);
    /** Returns the create-table suffix or empty string. */
    protected abstract @NotNull String createTableSuffix();
    /** Returns dialect-specific upsert suffix for inserted column identifiers. */
    protected abstract @NotNull String upsertClause(@NotNull TableSchematic schematic, @NotNull List<String> columns);
    /** Reads whether the table exists and its columns using backend metadata. */
    protected abstract @NotNull List<ExistingColumn> readExistingColumns(@NotNull Connection connection, @NotNull String table);
    /** Executes any one-time initialization that requires a live connection. */
    protected void initialize(@NotNull Connection connection) throws SQLException { }

    /** Exposes dialect-safe quoting for focused tests and SQL helpers. */
    protected final @NotNull String quote(@NotNull String identifier) {
        if (!SAFE_IDENTIFIER.matcher(Objects.requireNonNull(identifier, "identifier")).matches())
            throw new IllegalArgumentException("Unsafe SQL identifier: " + identifier);
        return quoteIdentifier(identifier);
    }

    @Override public final void ensureTable(@NotNull TableSchematic schema) {
        Objects.requireNonNull(schema, "schematic");
        withConnection(connection -> {
            List<ExistingColumn> current = readExistingColumns(connection, schema.getName());
            boolean exists = !current.isEmpty();
            SchemaPlan plan = SchemaReconciler.reconcile(schema, exists, current);
            if (plan.createTable()) execute(connection, createSql(schema));
            else for (ColumnDefinition column : plan.columnsToAdd())
                execute(connection, "ALTER TABLE " + quote(schema.getName()) + " ADD COLUMN " + columnSql(column));
            return null;
        });
    }

    /** Builds backend-neutral CREATE TABLE SQL for use by dialect implementations and tests. */
    protected final @NotNull String createSql(@NotNull TableSchematic schema) {
        StringJoiner definitions = new StringJoiner(", ");
        for (ColumnDefinition column : schema.getColumns()) definitions.add(columnSql(column));
        return "CREATE TABLE " + quote(schema.getName()) + " (" + definitions + ")" + createTableSuffix();
    }

    private String columnSql(ColumnDefinition column) {
        StringBuilder sql = new StringBuilder(quote(column.getName())).append(' ').append(sqlType(column));
        if (column.isPrimaryKey() && column.isAutoIncrement()) sql.append(autoIncrementClause(column));
        else {
            if (column.isPrimaryKey()) sql.append(" PRIMARY KEY");
            if (!column.isNullable()) sql.append(" NOT NULL");
        }
        if (column.getDefaultValue() != null) sql.append(" DEFAULT ").append(defaultLiteral(column));
        return sql.toString();
    }

    /** Returns dialect-specific inline auto increment clause. */
    protected abstract @NotNull String autoIncrementClause(@NotNull ColumnDefinition column);

    private String defaultLiteral(ColumnDefinition column) {
        Object value = column.getDefaultValue();
        return switch (column.getType().getKind()) {
            case BOOLEAN -> Boolean.TRUE.equals(value) ? "1" : "0";
            case INT, LONG, DOUBLE -> value.toString();
            case VARCHAR, TEXT, LONGTEXT -> "'" + value.toString().replace("'", "''") + "'";
        };
    }

    @Override public final @NotNull Row insert(@NotNull TableSchematic schema, @NotNull RowValues values) {
        Map<String,Object> data = validated(schema, values);
        return withConnection(c -> insert(c, schema, data));
    }

    private Row insert(Connection c, TableSchematic schema, Map<String,Object> data) throws SQLException {
        List<String> names = new ArrayList<>(data.keySet());
        String sql;
        if (names.isEmpty()) sql = "INSERT INTO " + quote(schema.getName()) + " DEFAULT VALUES";
        else sql = "INSERT INTO " + quote(schema.getName()) + " (" + quoted(names) + ") VALUES (" + placeholders(names.size()) + ")";
        try (PreparedStatement statement = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(statement, schema, names, data);
            statement.executeUpdate();
            Map<String,Object> result = new LinkedHashMap<>(data);
            ColumnDefinition pk = schema.getPrimaryKey();
            if (!result.containsKey(pk.getName()) && pk.isAutoIncrement()) {
                Object key = generatedKey(statement);
                result.put(pk.getName(), pk.getType().convert(key));
            }
            return new Row(schema, result);
        }
    }

    private Object generatedKey(PreparedStatement statement) throws SQLException {
        try (ResultSet keys = statement.getGeneratedKeys()) {
            if (keys.next()) return keys.getObject(1);
        }
        throw new SQLException("Driver did not return a generated primary key");
    }

    @Override public final void set(@NotNull TableSchematic schema, @NotNull RowValues values) {
        Map<String,Object> data = validated(schema, values);
        if (!data.containsKey(schema.getPrimaryKey().getName())) throw new IllegalArgumentException("set requires primary key");
        withConnection(c -> { upsert(c, schema, data); return null; });
    }

    private void upsert(Connection c, TableSchematic schema, Map<String,Object> data) throws SQLException {
        List<String> names = new ArrayList<>(data.keySet());
        String sql = "INSERT INTO " + quote(schema.getName()) + " (" + quoted(names) + ") VALUES (" + placeholders(names.size()) + ")" + upsertClause(schema, names);
        try (PreparedStatement statement = c.prepareStatement(sql)) { bind(statement, schema, names, data); statement.executeUpdate(); }
    }

    @Override public final @Nullable Row get(@NotNull TableSchematic schema, @NotNull Object primaryKey) {
        ColumnDefinition pk = schema.getPrimaryKey();
        Object converted = pk.getType().convert(primaryKey);
        return withConnection(c -> selectOne(c, schema, Filter.eq(pk.getName(), converted), QueryOptions.builder().limit(1).build()));
    }

    @Override public final @NotNull List<Row> query(@NotNull TableSchematic schema, @NotNull Filter filter, @NotNull QueryOptions options) {
        Objects.requireNonNull(filter).validate(schema); Objects.requireNonNull(options).validate(schema);
        return withConnection(c -> query(c, schema, filter, options));
    }

    private List<Row> query(Connection c, TableSchematic schema, Filter filter, QueryOptions options) throws SQLException {
        SqlFragment where = compileFilter(schema, filter);
        StringBuilder sql = new StringBuilder("SELECT ").append(allColumns(schema)).append(" FROM ").append(quote(schema.getName())).append(" WHERE ").append(where.sql());
        if (options.getOrderBy() != null) sql.append(" ORDER BY ").append(quote(options.getOrderBy())).append(' ').append(options.getDirection().name());
        appendPagination(sql, options);
        try (PreparedStatement statement = c.prepareStatement(sql.toString())) {
            bindParameters(statement, schema, where.parameters(), 1);
            bindPagination(statement, options, where.parameters().size() + 1);
            try (ResultSet result = statement.executeQuery()) {
                List<Row> rows = new ArrayList<>(); while (result.next()) rows.add(readRow(schema, result)); return List.copyOf(rows);
            }
        }
    }

    /** Appends dialect pagination; bindings are supplied separately to keep values parameterized. */
    protected void appendPagination(StringBuilder sql, QueryOptions options) {
        if (options.getLimit() != Integer.MAX_VALUE) sql.append(" LIMIT ?");
        if (options.getOffset() > 0) { if (options.getLimit() == Integer.MAX_VALUE) sql.append(" LIMIT 18446744073709551615"); sql.append(" OFFSET ?"); }
    }
    /** Binds pagination values in the same order as {@link #appendPagination}. */
    protected void bindPagination(PreparedStatement statement, QueryOptions options, int index) throws SQLException {
        if (options.getLimit() != Integer.MAX_VALUE) statement.setInt(index++, options.getLimit());
        if (options.getOffset() > 0) statement.setInt(index, options.getOffset());
    }

    private @Nullable Row selectOne(Connection c, TableSchematic schema, Filter filter, QueryOptions options) throws SQLException {
        List<Row> rows = query(c, schema, filter, options); return rows.isEmpty() ? null : rows.get(0);
    }

    @Override public final int update(@NotNull TableSchematic schema, @NotNull Filter filter, @NotNull RowValues values) {
        Objects.requireNonNull(filter).validate(schema); Map<String,Object> data = validated(schema, values);
        if (data.isEmpty()) return 0;
        return withConnection(c -> {
            SqlFragment where = compileFilter(schema, filter);
            StringJoiner set = new StringJoiner(", "); for (String name : data.keySet()) set.add(quote(name) + " = ?");
            try (PreparedStatement statement = c.prepareStatement("UPDATE " + quote(schema.getName()) + " SET " + set + " WHERE " + where.sql())) {
                int index = bind(statement, schema, new ArrayList<>(data.keySet()), data); bindParameters(statement, schema, where.parameters(), index);
                return statement.executeUpdate();
            }
        });
    }

    @Override public final int delete(@NotNull TableSchematic schema, @NotNull Filter filter) {
        Objects.requireNonNull(filter).validate(schema);
        return withConnection(c -> executeFilterStatement(c, schema, "DELETE FROM " + quote(schema.getName()), filter));
    }
    @Override public final long count(@NotNull TableSchematic schema, @NotNull Filter filter) {
        Objects.requireNonNull(filter).validate(schema);
        return withConnection(c -> {
            SqlFragment where = compileFilter(schema, filter);
            try (PreparedStatement statement = c.prepareStatement("SELECT COUNT(*) FROM " + quote(schema.getName()) + " WHERE " + where.sql())) {
                bindParameters(statement, schema, where.parameters(), 1); try (ResultSet rs = statement.executeQuery()) { rs.next(); return rs.getLong(1); }
            }
        });
    }
    @Override public final boolean exists(@NotNull TableSchematic schema, @NotNull Filter filter) {
        Objects.requireNonNull(filter).validate(schema);
        return withConnection(c -> {
            SqlFragment where = compileFilter(schema, filter);
            try (PreparedStatement statement = c.prepareStatement("SELECT 1 FROM " + quote(schema.getName()) + " WHERE " + where.sql() + " LIMIT 1")) {
                bindParameters(statement, schema, where.parameters(), 1); try (ResultSet rs = statement.executeQuery()) { return rs.next(); }
            }
        });
    }
    @Override public final boolean delete(@NotNull TableSchematic schema, @NotNull Object key) {
        ColumnDefinition pk = schema.getPrimaryKey();
        return withConnection(c -> {
            try (PreparedStatement statement = c.prepareStatement("DELETE FROM " + quote(schema.getName()) + " WHERE " + quote(pk.getName()) + " = ?")) {
                bindValue(statement, 1, pk, pk.getType().convert(key)); return statement.executeUpdate() > 0;
            }
        });
    }

    @Override public final @NotNull List<Row> insertAll(@NotNull TableSchematic schema, @NotNull Collection<RowValues> values) {
        List<Map<String,Object>> rows = values.stream().map(v -> validated(schema, v)).toList();
        return transactionConnection(c -> { List<Row> result = new ArrayList<>(); for (Map<String,Object> row : rows) result.add(insert(c, schema, row)); return List.copyOf(result); });
    }
    @Override public final void setAll(@NotNull TableSchematic schema, @NotNull Collection<RowValues> values) {
        List<Map<String,Object>> rows = values.stream().map(v -> validated(schema, v)).toList();
        transactionConnection(c -> { for (Map<String,Object> row : rows) upsert(c, schema, row); return null; });
    }
    @Override public final int deleteAll(@NotNull TableSchematic schema, @NotNull Collection<?> keys) {
        List<?> copy = List.copyOf(keys); if (copy.isEmpty()) return 0;
        ColumnDefinition pk = schema.getPrimaryKey();
        return transactionConnection(c -> { int count = 0; for (Object key : copy) try (PreparedStatement s = c.prepareStatement("DELETE FROM " + quote(schema.getName()) + " WHERE " + quote(pk.getName()) + " = ?")) { bindValue(s, 1, pk, pk.getType().convert(key)); count += s.executeUpdate(); } return count; });
    }

    @Override public final @NotNull TransactionResult transaction(@NotNull TableSchematic schema, @NotNull Consumer<TransactionContext> work) {
        Objects.requireNonNull(schema); Objects.requireNonNull(work);
        try (Connection connection = connection()) {
            boolean previous = connection.getAutoCommit(); connection.setAutoCommit(false);
            try {
                TransactionContext context = new JdbcTransactionContext(connection, schema);
                work.accept(context); connection.commit(); connection.setAutoCommit(previous); return TransactionResult.success(0);
            } catch (Throwable failure) {
                try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                StructuredDataException error = failure instanceof StructuredDataException s ? s : new StructuredDataException("SQL transaction failed and was rolled back", failure);
                return TransactionResult.failure(error, 0);
            } finally { try { connection.setAutoCommit(previous); } catch (SQLException ignored) { } }
        } catch (SQLException e) { throw failure("Could not open SQL transaction", e); }
    }

    private final class JdbcTransactionContext implements TransactionContext {
        private final Connection connection; private final TableSchematic schema;
        JdbcTransactionContext(Connection connection, TableSchematic schema) { this.connection = connection; this.schema = schema; }
        private <T> T sql(SqlFunction<Connection,T> action) { try { return action.apply(connection); } catch (SQLException e) { throw failure("SQL transaction operation failed", e); } }
        public Row insert(RowValues values) { return sql(c -> AbstractSqlStorageAdapter.this.insert(c, schema, validated(schema, values))); }
        public void set(RowValues values) { sql(c -> { upsert(c, schema, validated(schema, values)); return null; }); }
        public @Nullable Row get(Object key) { ColumnDefinition pk = schema.getPrimaryKey(); return sql(c -> selectOne(c, schema, Filter.eq(pk.getName(), pk.getType().convert(key)), QueryOptions.builder().limit(1).build())); }
        public List<Row> query(Filter filter) { return query(filter, QueryOptions.defaults()); }
        public List<Row> query(Filter filter, QueryOptions options) { filter.validate(schema); options.validate(schema); return sql(c -> AbstractSqlStorageAdapter.this.query(c, schema, filter, options)); }
        public int update(Filter filter, RowValues values) { return sql(c -> AbstractSqlStorageAdapter.this.updateOn(c, schema, filter, values)); }
        public boolean delete(Object key) { ColumnDefinition pk = schema.getPrimaryKey(); return sql(c -> deleteOn(c, schema, pk.getType().convert(key))); }
        public int delete(Filter filter) { filter.validate(schema); return sql(c -> executeFilterStatement(c, schema, "DELETE FROM " + quote(schema.getName()), filter)); }
        public long count(Filter filter) { filter.validate(schema); return sql(c -> countOn(c, schema, filter)); }
    }

    private int updateOn(Connection c, TableSchematic schema, Filter filter, RowValues values) throws SQLException {
        filter.validate(schema); Map<String,Object> data = validated(schema, values); if (data.isEmpty()) return 0;
        SqlFragment where = compileFilter(schema, filter); StringJoiner set = new StringJoiner(", "); data.keySet().forEach(name -> set.add(quote(name) + " = ?"));
        try (PreparedStatement statement = c.prepareStatement("UPDATE " + quote(schema.getName()) + " SET " + set + " WHERE " + where.sql())) {
            int index = bind(statement, schema, new ArrayList<>(data.keySet()), data); bindParameters(statement, schema, where.parameters(), index); return statement.executeUpdate();
        }
    }
    private boolean deleteOn(Connection c, TableSchematic schema, Object key) throws SQLException {
        ColumnDefinition pk = schema.getPrimaryKey(); try (PreparedStatement s = c.prepareStatement("DELETE FROM " + quote(schema.getName()) + " WHERE " + quote(pk.getName()) + " = ?")) { bindValue(s,1,pk,key); return s.executeUpdate()>0; }
    }
    private long countOn(Connection c, TableSchematic schema, Filter filter) throws SQLException {
        SqlFragment where = compileFilter(schema, filter); try (PreparedStatement s = c.prepareStatement("SELECT COUNT(*) FROM " + quote(schema.getName()) + " WHERE " + where.sql())) { bindParameters(s,schema,where.parameters(),1); try(ResultSet rs=s.executeQuery()){rs.next();return rs.getLong(1);} }
    }

    private int executeFilterStatement(Connection c, TableSchematic schema, String prefix, Filter filter) throws SQLException {
        SqlFragment where = compileFilter(schema, filter); try (PreparedStatement s = c.prepareStatement(prefix + " WHERE " + where.sql())) { bindParameters(s,schema,where.parameters(),1); return s.executeUpdate(); }
    }

    /** Compiles a validated Filter tree to SQL plus ordered bind values. */
    protected final @NotNull String sqlForFilter(@NotNull TableSchematic schema, @NotNull Filter filter) { filter.validate(schema); return compileFilter(schema, filter).sql(); }
    private SqlFragment compileFilter(TableSchematic schema, Filter filter) {
        if (filter instanceof Filter.All) return new SqlFragment("1 = 1", List.of());
        if (filter instanceof Filter.Comparison f) {
            String col = quote(f.column());
            return switch (f.op()) {
                case IS_NULL -> new SqlFragment(col + " IS NULL", List.of());
                case IS_NOT_NULL -> new SqlFragment(col + " IS NOT NULL", List.of());
                case EQ -> new SqlFragment(col + " = ?", List.of(new BoundValue(f.column(), f.value())));
                case NOT_EQ -> new SqlFragment(col + " <> ?", List.of(new BoundValue(f.column(), f.value())));
                case GT -> new SqlFragment(col + " > ?", List.of(new BoundValue(f.column(), f.value())));
                case GTE -> new SqlFragment(col + " >= ?", List.of(new BoundValue(f.column(), f.value())));
                case LT -> new SqlFragment(col + " < ?", List.of(new BoundValue(f.column(), f.value())));
                case LTE -> new SqlFragment(col + " <= ?", List.of(new BoundValue(f.column(), f.value())));
            };
        }
        if (filter instanceof Filter.In f) {
            if (f.values().isEmpty()) return new SqlFragment("1 = 0", List.of());
            return new SqlFragment(quote(f.column()) + " IN (" + placeholders(f.values().size()) + ")", f.values().stream().map(v -> new BoundValue(f.column(), v)).toList());
        }
        if (filter instanceof Filter.Like f) return new SqlFragment(quote(f.column()) + " LIKE ?", List.of(new BoundValue(f.column(), f.pattern())));
        if (filter instanceof Filter.Not f) { SqlFragment child=compileFilter(schema,f.inner()); return new SqlFragment("NOT ("+child.sql()+")",child.parameters()); }
        List<Filter> children; String join;
        if (filter instanceof Filter.And f) { children=f.children(); join=" AND "; }
        else { Filter.Or f=(Filter.Or)filter; children=f.children(); join=" OR "; }
        List<String> parts=new ArrayList<>(); List<BoundValue> params=new ArrayList<>();
        for(Filter child:children){SqlFragment compiled=compileFilter(schema,child);parts.add("("+compiled.sql()+")");params.addAll(compiled.parameters());}
        return new SqlFragment(String.join(join,parts),params);
    }

    private String allColumns(TableSchematic schema) { StringJoiner j=new StringJoiner(", "); for(ColumnDefinition c:schema.getColumns())j.add(quote(c.getName()));return j.toString(); }
    private String quoted(List<String> names) { StringJoiner j=new StringJoiner(", "); names.forEach(n->j.add(quote(n)));return j.toString(); }
    private static String placeholders(int count) { return String.join(", ", Collections.nCopies(count,"?")); }
    private int bind(PreparedStatement s, TableSchematic schema, List<String> names, Map<String,Object> data) throws SQLException { int i=1; for(String name:names)bindValue(s,i++,schema.getColumn(name),data.get(name)); return i; }
    private void bindParameters(PreparedStatement s, TableSchematic schema, List<BoundValue> params, int start) throws SQLException { int i=start; for(BoundValue value:params)bindValue(s,i++,schema.getColumn(value.column()),value.value()); }
    private void bindValue(PreparedStatement s,int index,ColumnDefinition column,Object value)throws SQLException {
        if(value==null){s.setNull(index,sqlJdbcType(column));return;}
        Object converted=column.getType().convert(value);
        switch(column.getType().getKind()){
            case BOOLEAN -> s.setInt(index,Boolean.TRUE.equals(converted)?1:0);
            case INT -> s.setInt(index,(Integer)converted);
            case LONG -> s.setLong(index,(Long)converted);
            case DOUBLE -> s.setDouble(index,(Double)converted);
            case VARCHAR,TEXT,LONGTEXT -> s.setString(index,(String)converted);
        }
    }
    private int sqlJdbcType(ColumnDefinition c){return switch(c.getType().getKind()){case BOOLEAN,INT->Types.INTEGER;case LONG->Types.BIGINT;case DOUBLE->Types.DOUBLE;case VARCHAR,TEXT,LONGTEXT->Types.VARCHAR;};}
    private Row readRow(TableSchematic schema,ResultSet rs)throws SQLException{
        Map<String,Object> values=new LinkedHashMap<>();
        for(ColumnDefinition column:schema.getColumns()){
            Object raw=rs.getObject(column.getName()); if(raw==null){values.put(column.getName(),null);continue;}
            Object decoded=switch(column.getType().getKind()){
                case BOOLEAN -> raw instanceof Boolean b ? b : ((Number)raw).intValue()!=0;
                case INT -> ((Number)raw).intValue(); case LONG -> ((Number)raw).longValue(); case DOUBLE -> ((Number)raw).doubleValue();
                case VARCHAR,TEXT,LONGTEXT -> raw.toString();
            };
            values.put(column.getName(),column.getType().convert(decoded));
        }
        return new Row(schema,values);
    }
    private Map<String,Object> validated(TableSchematic schema,RowValues values){ Objects.requireNonNull(schema);Objects.requireNonNull(values);if(!schema.equals(values.buildRow().getSchema()))throw new SchemaMismatchException("RowValues schema does not match table '"+schema.getName()+"'");return values.build(); }
    private <T> T withConnection(SqlFunction<Connection,T> work){ try(Connection c=connection()){return work.apply(c);}catch(SQLException e){throw failure("SQL storage operation failed",e);} }
    private <T> T transactionConnection(SqlFunction<Connection,T> work){ try(Connection c=connection()){boolean auto=c.getAutoCommit();c.setAutoCommit(false);try{T result=work.apply(c);c.commit();return result;}catch(Throwable e){try{c.rollback();}catch(SQLException r){e.addSuppressed(r);}if(e instanceof RuntimeException r)throw r;throw failure("SQL batch rolled back",e);}finally{c.setAutoCommit(auto);}}catch(SQLException e){throw failure("SQL batch failed",e);} }
    private Connection connection() throws SQLException { if(closed.get())throw new SQLException("Adapter is closed");Connection c=dataSource.getConnection();try{initialize(c);return c;}catch(SQLException e){c.close();throw e;} }
    private static void execute(Connection c,String sql)throws SQLException{try(Statement s=c.createStatement()){s.execute(sql);}}
    private static StructuredDataException failure(String message,Throwable cause){return new StructuredDataException(message,cause);}
    @Override public final void close(){if(closed.compareAndSet(false,true))dataSource.close();}
    private record BoundValue(String column,Object value){}
    private record SqlFragment(String sql,List<BoundValue> parameters){}
    @FunctionalInterface private interface SqlFunction<T,R>{R apply(T value)throws SQLException;}
}
