package app.dodb.smd.eventstore.storage.postgres;

import app.dodb.smd.aggregate.SnapshotStore;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.ConnectionProvider;
import app.dodb.smd.api.message.MessageId;
import app.dodb.smd.eventstore.storage.EventStorageException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

import static app.dodb.smd.api.utils.ValidationUtils.requirePositive;
import static java.util.Objects.requireNonNull;

public class PostgresSnapshotStore implements SnapshotStore {

    private final ConnectionProvider connections;
    private final ObjectMapper mapper;
    private final int revision;

    public PostgresSnapshotStore(ConnectionProvider connections, ObjectMapper mapper, int revision) {
        this.connections = requireNonNull(connections);
        this.mapper = requireNonNull(mapper);
        this.revision = requirePositive("Snapshot revision", revision);
    }

    @Override
    public <S extends Record> Optional<Snapshot<S>> load(Subject subject, Class<S> stateType) {
        return connections.doWithConnection(connection -> {
            try (var statement = connection.prepareStatement("""
                SELECT state, subject_version, last_event_id FROM smd_aggregate_snapshot
                WHERE subject_type = ? AND subject_id = ? AND revision = ?
                """)) {
                statement.setString(1, subject.type());
                statement.setString(2, subject.id());
                statement.setInt(3, revision);
                try (var row = statement.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    var state = mapper.readValue(row.getString("state"), stateType);
                    var lastEventId = new MessageId(row.getObject("last_event_id", UUID.class));
                    return Optional.of(new Snapshot<>(state, row.getLong("subject_version"), lastEventId));
                }
            } catch (SQLException | JacksonException e) {
                throw new EventStorageException("Failed to load snapshot for " + subject + " at revision " + revision, e);
            }
        });
    }

    @Override
    public void save(Subject subject, Snapshot<?> snapshot) {
        connections.doWithConnection(connection -> {
            // A nested command can schedule a newer snapshot before its caller schedules this one.
            try (var statement = connection.prepareStatement("""
                INSERT INTO smd_aggregate_snapshot (subject_type, subject_id, revision, subject_version, last_event_id, state)
                VALUES (?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (subject_type, subject_id, revision) DO UPDATE
                SET subject_version = EXCLUDED.subject_version, last_event_id = EXCLUDED.last_event_id, state = EXCLUDED.state
                WHERE smd_aggregate_snapshot.subject_version < EXCLUDED.subject_version
                """)) {
                statement.setString(1, subject.type());
                statement.setString(2, subject.id());
                statement.setInt(3, revision);
                statement.setLong(4, snapshot.version());
                statement.setObject(5, snapshot.lastEventId().value());
                statement.setString(6, mapper.writeValueAsString(snapshot.state()));
                var written = statement.executeUpdate();
                if (written != 0 && written != 1) {
                    throw new EventStorageException("Expected zero or one snapshot write for " + subject + ", found " + written);
                }
            } catch (SQLException | JacksonException e) {
                throw new EventStorageException("Failed to save snapshot for " + subject + " at version " + snapshot.version(), e);
            }
        });
    }
}
