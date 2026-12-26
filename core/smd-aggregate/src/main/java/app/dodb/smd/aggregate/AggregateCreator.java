package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;

public interface AggregateCreator<S extends Record, E extends Event> {

    AggregateContext<S, E> create(E event);
}
