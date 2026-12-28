package app.dodb.smd.api.event.bus;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.delivery.EventSink;
import app.dodb.smd.api.event.delivery.EventSinkContext;
import app.dodb.smd.api.event.delivery.EventSinkInterceptor;
import app.dodb.smd.api.event.delivery.EventSinkInterceptorChain;
import app.dodb.smd.api.metadata.Metadata;
import app.dodb.smd.api.metadata.MetadataFactory;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static java.util.Objects.requireNonNull;

public class EventBus implements EventPublisher {

    private final MetadataFactory metadataFactory;
    private final List<EventBusInterceptor> interceptors;
    private final List<EventSinkInterceptor> sinkInterceptors;
    private final List<EventSink> eventSinks;
    private final ScopedValue<Batch> currentBatch = ScopedValue.newInstance();

    EventBus(MetadataFactory metadataFactory,
             List<EventBusInterceptor> interceptors,
             List<EventSinkInterceptor> sinkInterceptors,
             Collection<EventSink> eventSinks) {
        this.metadataFactory = requireNonNull(metadataFactory);
        this.interceptors = requireNonNull(interceptors);
        this.sinkInterceptors = requireNonNull(sinkInterceptors);
        this.eventSinks = List.copyOf(eventSinks);
    }

    @Override
    public <E extends Event> void publish(E event) {
        metadataFactory.createScope().run(
            metadata -> EventMessage.from(event, metadata),
            this.publication()
        );
    }

    @Override
    public <E extends Event> void publish(E event, Metadata eventMetadata) {
        metadataFactory.createScope(eventMetadata).run(
            metadata -> EventMessage.from(event, metadata),
            this.publication()
        );
    }

    @Override
    public <E extends Event> void publish(E event, UnaryOperator<Metadata> metadataUpdate) {
        metadataFactory.createScope(metadataUpdate).run(
            metadata -> EventMessage.from(event, metadata),
            this.publication()
        );
    }

    @Override
    public <E extends Event> void publish(EventMessage<E> eventMessage) {
        metadataFactory.createScope(eventMessage.metadata()).run(
            eventMessage::withMetadata,
            this.publication()
        );
    }

    @Override
    public void publishAll(List<? extends EventMessage<?>> events) {
        if (hasCurrentBatch()) {
            currentBatch.get().addAll(events);
            return;
        }

        var batch = new Batch(events);
        ScopedValue.where(currentBatch, batch).run(batch::publish);
    }

    private <E extends Event> Consumer<EventMessage<E>> publication() {
        if (hasCurrentBatch()) {
            return currentBatch.get()::add;
        }
        return this::publishNow;
    }

    private boolean hasCurrentBatch() {
        // Structured child tasks inherit the binding, but only the publishing thread owns the queue.
        return currentBatch.isBound()
            && currentBatch.get().owner == Thread.currentThread();
    }

    private <E extends Event> void publishNow(EventMessage<E> eventMessage) {
        var chain = EventBusInterceptorChain.<E>create(this::dispatch, interceptors);
        chain.proceed(eventMessage);
    }

    private <E extends Event> void dispatch(EventMessage<E> eventMessage) {
        for (var sink : eventSinks) {
            EventSinkInterceptorChain.<E>create(context -> context.sink().send(context.eventMessage()), sinkInterceptors)
                .proceed(new EventSinkContext<>(sink, eventMessage));
        }
    }

    private final class Batch {

        private final Thread owner = Thread.currentThread();
        private final ArrayDeque<EventMessage<?>> pending;

        private Batch(List<? extends EventMessage<?>> events) {
            pending = new ArrayDeque<>(events);
        }

        private void add(EventMessage<?> event) {
            pending.addLast(event);
        }

        private void addAll(List<? extends EventMessage<?>> events) {
            pending.addAll(List.copyOf(events));
        }

        private void publish() {
            while (!pending.isEmpty()) {
                var event = pending.removeFirst();
                MetadataFactory.runInScope(event, () -> publishNow(event));
            }
        }
    }
}
