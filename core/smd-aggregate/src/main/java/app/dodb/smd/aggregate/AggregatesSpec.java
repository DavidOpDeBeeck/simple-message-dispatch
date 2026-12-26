package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventPublisher;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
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
        if (fallback != null && !fallback.configured()) {
            throw new IllegalArgumentException("Incomplete anyAggregate() configuration. Select eventSourced(store).");
        }
        located.forEach(this::selection);
    }

    AggregateSpec selection(Class<?> aggregateClass) {
        var selection = selections.getOrDefault(aggregateClass, fallback);
        if (selection == null || !selection.configured()) {
            throw new IllegalArgumentException("No persistence configured for " + logClass(aggregateClass)
                + ". Select eventSourced(store) on aggregate(...) or anyAggregate().");
        }
        return selection;
    }

    public class AggregateSpec {

        private final String name;
        private Optional<Snapshots> snapshots = Optional.empty();
        private AggregateEventStore eventStore;

        private AggregateSpec(String name) {
            this.name = requireNonNull(name);
        }

        public AggregatesSpec eventSourced(AggregateEventStore store, Snapshots snapshots) {
            var policy = Optional.of(snapshots);
            var spec = eventSourced(store);
            this.snapshots = policy;
            return spec;
        }

        public AggregatesSpec eventSourced(AggregateEventStore store) {
            requireUnconfigured();
            eventStore = requireNonNull(store);
            return AggregatesSpec.this;
        }

        private boolean configured() {
            return eventStore != null;
        }

        private void requireUnconfigured() {
            if (configured()) {
                throw new IllegalArgumentException("Aggregate already configured: " + name);
            }
        }

        <S extends Record> AggregatePersistence<S> persistence(AggregateModel<S> model, EventPublisher publisher) {
            if (eventStore != null) {
                return new EventSourcedPersistence<>(model, eventStore, publisher, snapshots);
            }
            throw new IllegalArgumentException("No persistence configured for " + name);
        }
    }
}
