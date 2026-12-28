package app.dodb.smd.aggregate;

import static java.util.Objects.requireNonNull;

public record AggregateStateVersion<S extends Record>(S state, long version) {

    public AggregateStateVersion {
        requireNonNull(state);
        if (version < 0) {
            throw new IllegalArgumentException("Expected a non-negative aggregate version, found " + version);
        }
    }
}
