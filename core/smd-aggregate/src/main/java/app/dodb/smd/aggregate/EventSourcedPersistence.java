package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.TransactionProvider;

import java.util.List;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

record EventSourcedPersistence<S extends Record>(AggregateModel<S> model, AggregateEventStore store, EventPublisher publisher)
    implements AggregatePersistence<S> {

    EventSourcedPersistence {
        requireNonNull(model);
        requireNonNull(store);
        requireNonNull(publisher);
    }

    @Override
    public TransactionProvider transactionProvider() {
        return store.transactionProvider();
    }

    @Override
    public Optional<Loaded<S>> load(Subject subject) {
        var history = store.loadSubjectStream(subject);
        if (history.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Loaded<>(model.replay(null, history), history.size()));
    }

    @Override
    public void save(Subject subject, long expectedVersion, S state, List<EventMessage<?>> events) {
        store.appendAndPublish(subject, expectedVersion, events, publisher);
    }
}
