package de.peachbiscuit174.peachlib.data.structured;

import de.peachbiscuit174.peachlib.api.data.structured.ColumnDefinition;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Objects;

/** Immutable, non-destructive schema reconciliation result for an adapter to apply. */
public record SchemaPlan(boolean createTable, @NotNull List<ColumnDefinition> columnsToAdd) {
    /** Validates and defensively copies planned column additions. */
    public SchemaPlan {
        columnsToAdd = List.copyOf(Objects.requireNonNull(columnsToAdd, "columnsToAdd"));
        if (createTable && !columnsToAdd.isEmpty()) {
            throw new IllegalArgumentException("A create-table plan cannot also add columns");
        }
    }

    /** Returns whether the plan performs no schema changes. */
    public boolean isEmpty() {
        return !createTable && columnsToAdd.isEmpty();
    }
}
