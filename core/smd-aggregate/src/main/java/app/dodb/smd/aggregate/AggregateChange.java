package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;

import java.util.List;

import static java.util.Objects.requireNonNull;

public record AggregateChange<S extends Record>(Subject subject, long expectedVersion, S state, List<EventMessage<?>> events) {

    public AggregateChange {
        requireNonNull(subject);
        requireNonNull(state);
        events = List.copyOf(events);
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("Expected a non-negative aggregate version, found " + expectedVersion);
        }
    }
}
