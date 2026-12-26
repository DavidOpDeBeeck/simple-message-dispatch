package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.message.MessageId;

import java.util.Optional;

import static java.util.Objects.requireNonNull;

public interface SnapshotStore {

    <S extends Record> Optional<Snapshot<S>> load(Subject subject, Class<S> stateType);

    void save(Subject subject, Snapshot<?> snapshot);

    record Snapshot<S extends Record>(S state, long version, MessageId lastEventId) {

        public Snapshot {
            requireNonNull(state);
            requireNonNull(lastEventId);
            if (version < 1) {
                throw new IllegalArgumentException("Expected a positive snapshot version, found " + version);
            }
        }
    }
}
