package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.TransactionProvider;

import java.util.Optional;

import static java.util.Objects.requireNonNull;

public interface AggregateStateStore {

    TransactionProvider transactionProvider();

    <S extends Record> Optional<StoredState<S>> load(Subject subject, Class<S> stateType);

    void save(Subject subject, long expectedVersion, Record state);

    record StoredState<S extends Record>(S state, long version) {

        public StoredState {
            requireNonNull(state);
            if (version < 1) {
                throw new IllegalArgumentException("Expected a positive stored state version, found " + version);
            }
        }
    }
}
