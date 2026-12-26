package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;

import java.util.List;
import java.util.function.Predicate;

import static app.dodb.smd.api.utils.ValidationUtils.requirePositive;
import static java.util.Objects.requireNonNull;

public record Snapshots(SnapshotStore store, Predicate<Batch> condition) {

    public Snapshots {
        requireNonNull(store);
        requireNonNull(condition);
    }

    public Snapshots(int interval, SnapshotStore store) {
        this(store, atInterval(interval));
    }

    public static Snapshots every(int events, SnapshotStore store) {
        return new Snapshots(events, store);
    }

    public static SnapshotSpec in(SnapshotStore store) {
        return new SnapshotSpec(store);
    }

    private static Predicate<Batch> atInterval(int interval) {
        requirePositive("Snapshot interval", interval);
        return batch -> batch.crossesInterval(interval);
    }

    public static class SnapshotSpec {

        private final SnapshotStore store;

        private SnapshotSpec(SnapshotStore store) {
            this.store = requireNonNull(store);
        }

        public Snapshots every(int events) {
            return when(atInterval(events));
        }

        public Snapshots on(Class<? extends Event> eventType) {
            requireNonNull(eventType);
            return when(batch -> batch.on(eventType));
        }

        public Snapshots when(Predicate<Batch> condition) {
            return new Snapshots(store, condition);
        }
    }

    public record Batch(Subject subject, long previousVersion, Record state, List<EventMessage<?>> events) {

        public Batch {
            requireNonNull(subject);
            requireNonNull(state);
            events = List.copyOf(events);
            if (previousVersion < 0) {
                throw new IllegalArgumentException("Expected a non-negative previous version for " + subject + ", found " + previousVersion);
            }
            if (events.isEmpty()) {
                throw new IllegalArgumentException("Expected at least one event in a snapshot batch for " + subject);
            }
        }

        public long version() {
            return previousVersion + events.size();
        }

        public boolean every(int interval) {
            return crossesInterval(requirePositive("Snapshot interval", interval));
        }

        private boolean crossesInterval(int interval) {
            return previousVersion / interval < version() / interval;
        }

        public boolean on(Class<? extends Event> eventType) {
            return events.stream().anyMatch(event -> eventType.isInstance(event.payload()));
        }
    }
}
