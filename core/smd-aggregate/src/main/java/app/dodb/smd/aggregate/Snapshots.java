package app.dodb.smd.aggregate;

import static app.dodb.smd.api.utils.ValidationUtils.requirePositive;
import static java.util.Objects.requireNonNull;

public record Snapshots(int interval, SnapshotStore store) {

    public Snapshots {
        requirePositive("Snapshot interval", interval);
        requireNonNull(store);
    }

    public static Snapshots every(int events, SnapshotStore store) {
        return new Snapshots(events, store);
    }

    boolean due(long previousVersion, long version) {
        return previousVersion / interval < version / interval;
    }
}
