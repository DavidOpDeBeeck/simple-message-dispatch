package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.metadata.MetadataFactory;

import java.util.ArrayList;
import java.util.List;

import static java.util.Objects.requireNonNull;

final class CommandAggregateContext<S extends Record, E extends Event> implements AggregateContext<S, E>, AutoCloseable {

    private final AggregateModel<S> model;
    private final MetadataFactory metadataFactory;
    private final List<EventMessage<?>> events = new ArrayList<>();
    private final Thread owner = Thread.currentThread();
    private S state;
    private boolean closed;

    CommandAggregateContext(AggregateModel<S> model, MetadataFactory metadataFactory, S state) {
        this.model = requireNonNull(model);
        this.metadataFactory = requireNonNull(metadataFactory);
        this.state = state;
    }

    AggregateContext<S, E> create(E event) {
        checkActive();
        if (state != null) {
            throw new IllegalStateException("AggregateCreator.create may only be called once for " + model.aggregateType());
        }
        apply(event);
        return this;
    }

    @Override
    public S state() {
        checkActive();
        return state;
    }

    @Override
    public S apply(E event) {
        checkActive();
        var message = EventMessage.from(event, metadataFactory.createScope().metadata());
        state = model.apply(state, message);
        events.add(message);
        return state;
    }

    @Override
    public void close() {
        closed = true;
    }

    List<EventMessage<?>> events() {
        return List.copyOf(events);
    }

    S resultingState() {
        if (state == null) {
            throw new IllegalStateException("Invalid aggregate creation: no events were applied. Call AggregateCreator.create once for " + model.aggregateClass().getName());
        }
        return state;
    }

    private void checkActive() {
        if (Thread.currentThread() != owner || closed) {
            throw new IllegalStateException("Aggregate context may only be used on the command handler thread while it runs: " + model.aggregateType());
        }
    }
}
