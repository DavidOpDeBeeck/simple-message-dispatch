package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.TransactionProvider;

import java.util.List;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

interface AggregatePersistence<S extends Record> {

    TransactionProvider transactionProvider();

    Optional<Loaded<S>> load(Subject subject);

    void save(Subject subject, long expectedVersion, S state, List<EventMessage<?>> events);

    record Loaded<S extends Record>(S state, long version) {
        public Loaded {
            requireNonNull(state);
            if (version < 0) {
                throw new IllegalArgumentException("Expected a non-negative aggregate version, found " + version);
            }
        }
    }
}
