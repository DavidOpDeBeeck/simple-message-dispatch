package app.dodb.smd.eventstore;

import app.dodb.smd.aggregate.AggregateEventStore;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.event.delivery.EventDelivery;
import app.dodb.smd.api.event.delivery.EventMedium;
import app.dodb.smd.api.event.delivery.EventSink;
import app.dodb.smd.api.event.delivery.EventSource;
import app.dodb.smd.api.framework.TransactionProvider;
import app.dodb.smd.api.message.MessageId;
import app.dodb.smd.eventstore.processing.EventStoreSource;
import app.dodb.smd.eventstore.storage.StoredEvent;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;

public class EventStore implements AggregateEventStore, EventMedium, AutoCloseable {

    public static final EventDelivery DELIVERY = new EventDelivery("event-store");

    private final EventStoreConfig config;
    private final EventStoreSink sink;
    private final EventStoreSource source;

    public EventStore(EventStoreConfig config) {
        this.config = requireNonNull(config);
        this.sink = new EventStoreSink(config);
        this.source = new EventStoreSource(config);
    }

    @Override
    public EventSink inlet() {
        return sink;
    }

    @Override
    public EventSource outlet() {
        return source;
    }

    public EventStoreConfig config() {
        return config;
    }

    @Override
    public TransactionProvider transactionProvider() {
        return config.getTransactionProvider();
    }

    @Override
    public void appendAndPublish(Subject subject, long expectedVersion, List<EventMessage<?>> events, EventPublisher publisher) {
        sink.appendAndPublish(subject, expectedVersion, events, publisher);
    }

    @Override
    public List<EventMessage<?>> loadSubjectStream(Subject subject) {
        return deserialize(subject, config.getEventStorage().loadSubjectStream(subject));
    }

    @Override
    public Optional<List<EventMessage<?>>> loadAfter(Subject subject, long version, MessageId lastEventId) {
        if (version < 1) {
            return Optional.empty();
        }
        // Verify the event at the boundary without deserializing its payload.
        var stored = config.getEventStorage().loadSubjectStream(subject, version - 1);
        if (stored.isEmpty() || stored.getFirst().subjectVersion().orElseThrow() != version || !stored.getFirst().eventId().equals(lastEventId)) {
            return Optional.empty();
        }
        return Optional.of(deserialize(subject, stored.subList(1, stored.size())));
    }

    private List<EventMessage<?>> deserialize(Subject subject, List<StoredEvent> stored) {
        var eventSerializer = config.getEventSerializer();
        var storedEvents = stored.stream().map(StoredEvent::serializedEvent);
        var pendingEvents = sink.pendingSubjectStream(subject).stream();

        return Stream.concat(storedEvents, pendingEvents)
            .<EventMessage<?>>map(eventSerializer::deserialize)
            .toList();
    }

    @Override
    public void close() {
        source.close();
    }
}
