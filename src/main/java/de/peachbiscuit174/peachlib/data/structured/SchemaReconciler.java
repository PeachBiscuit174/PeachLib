package de.peachbiscuit174.peachlib.data.structured;

import de.peachbiscuit174.peachlib.api.data.structured.ColumnDefinition;
import de.peachbiscuit174.peachlib.api.data.structured.ColumnType;
import de.peachbiscuit174.peachlib.api.data.structured.SchemaMismatchException;
import de.peachbiscuit174.peachlib.api.data.structured.TableSchematic;
import org.jetbrains.annotations.NotNull;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Produces conservative, backend-independent schema plans. Existing columns not declared
 * by the target schematic are left untouched. Type/primary-key/autoincrement changes and
 * VARCHAR length changes in either direction are rejected rather than guessed.
 */
public final class SchemaReconciler {
    private SchemaReconciler() { }

    /**
     * Compares an existing table description with the requested schematic.
     *
     * @param schematic requested immutable table schema
     * @param tableExists whether the table is already present
     * @param existingColumns current column metadata, ignored when the table is absent
     * @return a create-table, add-columns, or no-op plan
     * @throws SchemaMismatchException if the existing schema cannot be reconciled safely
     */
    public static @NotNull SchemaPlan reconcile(@NotNull TableSchematic schematic,
                                                 boolean tableExists,
                                                 @NotNull Collection<ExistingColumn> existingColumns) {
        Objects.requireNonNull(schematic, "schematic");
        Objects.requireNonNull(existingColumns, "existingColumns");
        if (!tableExists) {
            return new SchemaPlan(true, java.util.List.of());
        }

        Map<String, ExistingColumn> existing = new HashMap<>();
        for (ExistingColumn column : existingColumns) {
            Objects.requireNonNull(column, "existing column");
            if (existing.putIfAbsent(column.name(), column) != null) {
                throw mismatch("storage metadata contains duplicate column '" + column.name() + "'");
            }
        }

        Set<String> declaredPrimaryKeys = new HashSet<>();
        for (ColumnDefinition column : schematic.getColumns()) {
            if (column.isPrimaryKey()) declaredPrimaryKeys.add(column.getName());
        }
        Set<String> existingPrimaryKeys = new HashSet<>();
        for (ExistingColumn column : existing.values()) {
            if (column.primaryKey()) existingPrimaryKeys.add(column.name());
        }
        if (!declaredPrimaryKeys.equals(existingPrimaryKeys)) {
            throw mismatch("primary key changed from " + existingPrimaryKeys + " to " + declaredPrimaryKeys);
        }
        if (!declaredPrimaryKeys.isEmpty() && !existing.containsKey(schematic.getPrimaryKey().getName())) {
            throw mismatch("primary key column '" + schematic.getPrimaryKey().getName() + "' is missing");
        }

        java.util.List<ColumnDefinition> additions = new java.util.ArrayList<>();
        for (ColumnDefinition wanted : schematic.getColumns()) {
            ExistingColumn present = existing.get(wanted.getName());
            if (present == null) {
                if (wanted.isPrimaryKey()) {
                    throw mismatch("primary key column '" + wanted.getName() + "' is missing");
                }
                if (!wanted.isNullable() && wanted.getDefaultValue() == null) {
                    throw mismatch("new column '" + wanted.getName()
                            + "' must be nullable or have a default value");
                }
                additions.add(wanted);
                continue;
            }
            if (!present.type().equals(wanted.getType())) {
                String detail = "column '" + wanted.getName() + "' type changed from "
                        + present.type() + " to " + wanted.getType();
                if (present.type().getKind() == ColumnType.Kind.VARCHAR
                        && wanted.getType().getKind() == ColumnType.Kind.VARCHAR
                        && wanted.getType().getMaxLength() > present.type().getMaxLength()) {
                    detail += " (VARCHAR widening is conservatively treated as a mismatch)";
                }
                throw mismatch(detail);
            }
            if (present.primaryKey() != wanted.isPrimaryKey()) {
                throw mismatch("primary-key status changed for column '" + wanted.getName() + "'");
            }
            if (present.autoIncrement() != wanted.isAutoIncrement()) {
                throw mismatch("auto-increment status changed for column '" + wanted.getName() + "'");
            }
        }
        return new SchemaPlan(false, additions);
    }

    private static SchemaMismatchException mismatch(String message) {
        return new SchemaMismatchException("Cannot reconcile table schema: " + message);
    }
}
