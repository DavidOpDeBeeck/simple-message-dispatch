package app.dodb.smd.aggregate;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static java.util.Objects.requireNonNull;

public class AggregatesSpec {

    private final Map<Class<?>, AggregateSpec> selections = new HashMap<>();
    private AggregateSpec fallback;

    AggregatesSpec() {
    }

    public AggregateSpec aggregate(Class<?> aggregateClass) {
        var selection = new AggregateSpec(logClass(aggregateClass));
        if (selections.putIfAbsent(aggregateClass, selection) != null) {
            throw new IllegalArgumentException("Aggregate already configured: " + logClass(aggregateClass));
        }
        return selection;
    }

    public AggregateSpec anyAggregate() {
        if (fallback != null) {
            throw new IllegalArgumentException("Aggregate already configured: anyAggregate()");
        }
        fallback = new AggregateSpec("anyAggregate()");
        return fallback;
    }

    void validate(Set<Class<?>> located) {
        for (var entry : selections.entrySet()) {
            if (!located.contains(entry.getKey())) {
                throw new IllegalArgumentException("Configured aggregate was not discovered: " + logClass(entry.getKey()));
            }
        }
        if (fallback != null && fallback.store == null) {
            throw new IllegalArgumentException("Incomplete anyAggregate() configuration. Select eventSourced(store).");
        }
        located.forEach(this::store);
    }

    AggregateEventStore store(Class<?> aggregateClass) {
        var selection = selections.getOrDefault(aggregateClass, fallback);
        if (selection == null || selection.store == null) {
            throw new IllegalArgumentException("No persistence configured for " + logClass(aggregateClass)
                + ". Configure aggregate(...).eventSourced(store) or anyAggregate().eventSourced(store).");
        }
        return selection.store;
    }

    public class AggregateSpec {

        private final String name;
        private AggregateEventStore store;

        private AggregateSpec(String name) {
            this.name = requireNonNull(name);
        }

        public AggregatesSpec eventSourced(AggregateEventStore store) {
            if (this.store != null) {
                throw new IllegalArgumentException("Aggregate already configured: " + name);
            }
            this.store = requireNonNull(store);
            return AggregatesSpec.this;
        }
    }
}
