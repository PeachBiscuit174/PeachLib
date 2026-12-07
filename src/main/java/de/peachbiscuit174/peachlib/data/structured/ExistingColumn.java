package de.peachbiscuit174.peachlib.data.structured;

import de.peachbiscuit174.peachlib.api.data.structured.ColumnDefinition;
import de.peachbiscuit174.peachlib.api.data.structured.ColumnType;
import org.jetbrains.annotations.NotNull;

import java.util.Objects;

/** Backend-neutral metadata describing a column already present in storage. */
public record ExistingColumn(@NotNull String name, @NotNull ColumnType<?> type,
                             boolean nullable, boolean primaryKey, boolean autoIncrement) {
    /** Creates validated immutable metadata for an existing column. */
    public ExistingColumn {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        if (name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (autoIncrement && !primaryKey) {
            throw new IllegalArgumentException("autoIncrement requires a primary key");
        }
    }

    /** Creates metadata from a declared column definition. */
    public static @NotNull ExistingColumn from(@NotNull ColumnDefinition column) {
        Objects.requireNonNull(column, "column");
        return new ExistingColumn(column.getName(), column.getType(), column.isNullable(),
                column.isPrimaryKey(), column.isAutoIncrement());
    }
}
