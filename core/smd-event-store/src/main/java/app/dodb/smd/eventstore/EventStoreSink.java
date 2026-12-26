package app.dodb.smd.eventstore;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.event.delivery.EventDelivery;
import app.dodb.smd.api.event.delivery.EventSink;
import app.dodb.smd.api.framework.TransactionProvider;
import app.dodb.smd.api.message.MessageId;
import app.dodb.smd.eventstore.storage.EventStorage;
import app.dodb.smd.eventstore.storage.NewEvent;
import app.dodb.smd.serialization.EventSerializer;
import app.dodb.smd.serialization.SerializedEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static app.dodb.smd.eventstore.EventStoreMetadata.subjectVersion;
import static java.util.Objects.requireNonNull;

class EventStoreSink implements EventSink {

    private static final ScopedValue<MessageId> STAGED_EVENT = ScopedValue.newInstance();

    private final TransactionProvider transactionProvider;
    private final EventStorage eventStorage;
    private final EventSerializer eventSerializer;

    EventStoreSink(EventStoreConfig config) {
        requireNonNull(config);
        this.transactionProvider = config.getTransactionProvider();
        this.eventStorage = config.getEventStorage();
        this.eventSerializer = config.getEventSerializer();
    }

    @Override
    public <E extends Event> void send(EventMessage<E> eventMessage) {
        // Aggregate batches have already been routed to their owning store. Nested publications have their own IDs.
        if (STAGED_EVENT.isBound() && eventMessage.messageId().equals(STAGED_EVENT.get())) {
            return;
        }
        stage(eventMessage, eventSerializer.serialize(eventMessage));
    }

    void appendAndPublish(Subject subject, long expectedVersion, List<EventMessage<?>> events, EventPublisher publisher) {
        var batch = new ArrayList<EventMessage<?>>(events.size());
        for (var event : events) {
            var metadata = EventStoreMetadata.withSubjectVersion(event.metadata(), ++expectedVersion);
            batch.add(new EventMessage<>(event.messageId(), Optional.of(subject), event.payload(), metadata));
        }

        // A synchronous listener can immediately send another command against the same stream.
        var serialized = batch.stream().map(eventSerializer::serialize).toList();
        for (int i = 0; i < batch.size(); i++) {
            stage(batch.get(i), serialized.get(i));
        }
        for (var event : batch) {
            ScopedValue.where(STAGED_EVENT, event.messageId()).run(() -> publisher.publish(event));
        }
    }

    private void stage(EventMessage<?> eventMessage, SerializedEvent serializedEvent) {
        var subjectVersion = subjectVersion(eventMessage.metadata());
        var newEvent = subjectVersion
            .map(version -> NewEvent.from(serializedEvent, version))
            .orElseGet(() -> NewEvent.from(serializedEvent));

        if (subjectVersion.isEmpty()) {
            transactionProvider.defer(() -> eventStorage.append(newEvent));
            return;
        }

        var pendingSubjectStream = newEvent.subject()
            .map(this::pendingSubjectStream)
            .orElseThrow();
        pendingSubjectStream.add(serializedEvent);
        transactionProvider.defer(() -> {
            eventStorage.append(newEvent);
            pendingSubjectStream.remove(serializedEvent);
        });
    }

    List<SerializedEvent> pendingSubjectStream(Subject subject) {
        return transactionProvider.resource(this, () -> new ConcurrentHashMap<Subject, List<SerializedEvent>>())
            .computeIfAbsent(subject, _ -> new CopyOnWriteArrayList<>());
    }

    @Override
    public EventDelivery delivery() {
        return EventStore.DELIVERY;
    }
}
