package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.TransactionProvider;

import java.util.List;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

record StateStoredPersistence<S extends Record>(Class<S> stateType, AggregateStateStore store, EventPublisher publisher)
    implements AggregatePersistence<S> {

    StateStoredPersistence {
        requireNonNull(stateType);
        requireNonNull(store);
        requireNonNull(publisher);
    }

    @Override
    public TransactionProvider transactionProvider() {
        return store.transactionProvider();
    }

    @Override
    public Optional<Loaded<S>> load(Subject subject) {
        return store.load(subject, stateType).map(stored -> new Loaded<>(stored.state(), stored.version()));
    }

    @Override
    public void save(Subject subject, long expectedVersion, S state, List<EventMessage<?>> events) {
        // Synchronous reactions must load the result of the entire command.
        store.save(subject, expectedVersion, state);
        for (var event : events) {
            publisher.publish(new EventMessage<>(event.messageId(), Optional.of(subject), event.payload(), event.metadata()));
        }
    }
}
