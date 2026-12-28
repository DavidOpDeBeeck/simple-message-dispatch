package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.message.MessageId;
import app.dodb.smd.api.metadata.MetadataFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static java.util.Objects.requireNonNull;

final class CommandAggregateContext<S extends Record, E extends Event> implements AggregateContext<S, E>, AutoCloseable {

    private final AggregateModel<S> model;
    private final MetadataFactory metadataFactory;
    private final List<EventMessage<?>> events = new ArrayList<>();
    private final Thread owner = Thread.currentThread();
    private Subject subject;
    private S state;
    private boolean closed;

    CommandAggregateContext(AggregateModel<S> model, MetadataFactory metadataFactory) {
        this.model = requireNonNull(model);
        this.metadataFactory = requireNonNull(metadataFactory);
    }

    CommandAggregateContext(AggregateModel<S> model, MetadataFactory metadataFactory, Subject subject, S state) {
        this(model, metadataFactory);
        this.subject = requireNonNull(subject);
        this.state = requireNonNull(state);
    }

    AggregateContext<S, E> create(Event event) {
        checkActive();
        if (state != null) {
            throw new IllegalStateException("AggregateCreator.create may only be called once for " + model.aggregateType());
        }
        var message = EventMessage.from(event, metadataFactory.createScope().metadata());
        var declared = message.subject().orElseThrow(() -> new IllegalArgumentException(
            "Invalid aggregate creation: expected a non-blank @SubjectId on " + logClass(event.getClass())));
        var initial = model.create(message);
        var expected = model.subject(initial);
        if (!expected.equals(declared)) {
            throw new IllegalArgumentException("""
                Invalid aggregate creation: @SubjectId must match the created aggregate.

                    Event:
                    %s

                    Expected:
                    %s

                    Found:
                    %s
                """.formatted(logClass(event.getClass()), expected, declared));
        }
        subject = declared;
        state = initial;
        events.add(message);
        return this;
    }

    @Override
    public S state() {
        checkActive();
        return state;
    }

    @Override
    public AggregateContext<S, E> apply(E event) {
        checkActive();
        var message = new EventMessage<>(MessageId.generate(), Optional.of(subject), event, metadataFactory.createScope().metadata());
        state = model.update(state, message);
        events.add(message);
        return this;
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

    Subject subject() {
        return subject;
    }

    private void checkActive() {
        if (Thread.currentThread() != owner || closed) {
            throw new IllegalStateException("Aggregate context may only be used on the repository callback thread while it runs: " + model.aggregateType());
        }
    }
}
