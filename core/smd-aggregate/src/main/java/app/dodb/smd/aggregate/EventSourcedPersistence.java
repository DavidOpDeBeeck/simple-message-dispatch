package app.dodb.smd.aggregate;

import app.dodb.smd.aggregate.SnapshotStore.Snapshot;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.TransactionProvider;

import java.util.List;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

record EventSourcedPersistence<S extends Record>(AggregateModel<S> model, AggregateEventStore store, EventPublisher publisher,
                                                  Optional<Snapshots> snapshots)
    implements AggregatePersistence<S> {

    EventSourcedPersistence {
        requireNonNull(model);
        requireNonNull(store);
        requireNonNull(publisher);
        requireNonNull(snapshots);
    }

    @Override
    public TransactionProvider transactionProvider() {
        return store.transactionProvider();
    }

    @Override
    public Optional<Loaded<S>> load(Subject subject) {
        var snapshot = snapshots.flatMap(policy -> policy.store().load(subject, model.stateType()));
        if (snapshot.isPresent()) {
            var saved = snapshot.get();
            if (!model.aggregateId(saved.state()).toString().equals(subject.id())) {
                throw new IllegalStateException("Snapshot @AggregateId does not match " + subject);
            }
            var tail = store.loadAfter(subject, saved.version(), saved.lastEventId());
            if (tail.isPresent()) {
                var events = tail.get();
                return Optional.of(new Loaded<>(model.replay(saved.state(), events), saved.version() + events.size()));
            }
        }
        var history = store.loadSubjectStream(subject);
        if (history.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Loaded<>(model.replay(null, history), history.size()));
    }

    @Override
    public void save(Subject subject, long expectedVersion, S state, List<EventMessage<?>> events) {
        var due = snapshots.filter(policy -> policy.condition().test(new Snapshots.Batch(subject, expectedVersion, state, events)));
        store.appendAndPublish(subject, expectedVersion, events, publisher);
        due.ifPresent(policy -> {
            var snapshot = new Snapshot<>(state, expectedVersion + events.size(), events.getLast().messageId());
            // The stream append must succeed first, within the same transaction.
            transactionProvider().defer(() -> policy.store().save(subject, snapshot));
        });
    }
}
