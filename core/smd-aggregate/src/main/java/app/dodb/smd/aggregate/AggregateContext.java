package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;

public interface AggregateContext<S extends Record, E extends Event> {

    S state();

    AggregateContext<S, E> apply(E event);
}
