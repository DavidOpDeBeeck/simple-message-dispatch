package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Subject;

import java.util.Optional;

public interface AggregatePersistence<S extends Record> {

    Optional<AggregateStateVersion<S>> load(Subject subject);

    void save(AggregateChange<S> change);
}
