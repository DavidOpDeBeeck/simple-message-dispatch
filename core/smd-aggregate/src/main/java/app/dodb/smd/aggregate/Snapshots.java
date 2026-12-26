package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static app.dodb.smd.api.utils.ValidationUtils.requirePositive;
import static java.util.Objects.requireNonNull;

public record Snapshots(int interval, SnapshotStore store, Set<Class<? extends Event>> eventTypes) {

    public Snapshots {
        requirePositive("Snapshot interval", interval);
        requireNonNull(store);
        eventTypes = Set.copyOf(eventTypes);
    }

    public Snapshots(int interval, SnapshotStore store) {
        this(interval, store, Set.of());
    }

    public static Snapshots every(int events, SnapshotStore store) {
        return new Snapshots(events, store);
    }

    public static SnapshotSpec in(SnapshotStore store) {
        return new SnapshotSpec(store);
    }

    public Snapshots orOn(Class<? extends Event> eventType) {
        var types = new HashSet<>(eventTypes);
        types.add(eventType);
        return new Snapshots(interval, store, types);
    }

    boolean due(long previousVersion, List<EventMessage<?>> events) {
        var version = previousVersion + events.size();
        if (previousVersion / interval < version / interval) {
            return true;
        }
        return eventTypes.stream().anyMatch(type -> events.stream().anyMatch(event -> type.isInstance(event.payload())));
    }

    public static class SnapshotSpec {

        private final SnapshotStore store;

        private SnapshotSpec(SnapshotStore store) {
            this.store = requireNonNull(store);
        }

        public Snapshots every(int events) {
            return new Snapshots(events, store);
        }
    }
}
