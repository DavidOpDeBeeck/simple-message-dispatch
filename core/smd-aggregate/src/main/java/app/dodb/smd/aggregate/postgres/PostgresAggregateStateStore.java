package app.dodb.smd.aggregate.postgres;

import app.dodb.smd.aggregate.AggregateStateStore;
import app.dodb.smd.aggregate.ConcurrentAggregateChangeException;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.ConnectionProvider;
import app.dodb.smd.api.framework.TransactionProvider;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.sql.SQLException;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

public class PostgresAggregateStateStore implements AggregateStateStore {

    private final ConnectionProvider connections;
    private final TransactionProvider transactions;
    private final ObjectMapper mapper;

    public PostgresAggregateStateStore(ConnectionProvider connections, TransactionProvider transactions, ObjectMapper mapper) {
        this.connections = requireNonNull(connections);
        this.transactions = requireNonNull(transactions);
        this.mapper = requireNonNull(mapper);
    }

    @Override
    public TransactionProvider transactionProvider() {
        return transactions;
    }

    @Override
    public <S extends Record> Optional<StoredState<S>> load(Subject subject, Class<S> stateType) {
        return connections.doWithConnection(connection -> {
            try (var statement = connection.prepareStatement("""
                SELECT state, version FROM smd_aggregate_state
                WHERE subject_type = ? AND subject_id = ?
                """)) {
                statement.setString(1, subject.type());
                statement.setString(2, subject.id());
                try (var row = statement.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    var state = mapper.readValue(row.getString("state"), stateType);
                    return Optional.of(new StoredState<>(state, row.getLong("version")));
                }
            } catch (SQLException | JacksonException e) {
                throw new IllegalStateException("Failed to load " + stateType.getName() + " for " + subject, e);
            }
        });
    }

    @Override
    public void save(Subject subject, long expectedVersion, Record state) {
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("Expected a non-negative version for " + subject + ", found " + expectedVersion);
        }
        var sql = expectedVersion == 0 ? """
            INSERT INTO smd_aggregate_state (state, subject_type, subject_id, version)
            VALUES (?::jsonb, ?, ?, 1)
            ON CONFLICT (subject_type, subject_id) DO NOTHING
            """ : """
            UPDATE smd_aggregate_state SET state = ?::jsonb, version = version + 1
            WHERE subject_type = ? AND subject_id = ? AND version = ?
            """;
        connections.doWithConnection(connection -> {
            try (var statement = connection.prepareStatement(sql)) {
                statement.setString(1, mapper.writeValueAsString(state));
                statement.setString(2, subject.type());
                statement.setString(3, subject.id());
                if (expectedVersion > 0) {
                    statement.setLong(4, expectedVersion);
                }
                if (statement.executeUpdate() != 1) {
                    throw new ConcurrentAggregateChangeException(subject, expectedVersion);
                }
            } catch (SQLException | JacksonException e) {
                throw new IllegalStateException("Failed to save state for " + subject + " at expected version " + expectedVersion, e);
            }
        });
    }
}
