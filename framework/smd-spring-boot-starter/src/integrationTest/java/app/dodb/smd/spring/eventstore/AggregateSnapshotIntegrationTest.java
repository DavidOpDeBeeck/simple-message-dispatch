package app.dodb.smd.spring.eventstore;

import app.dodb.smd.aggregate.Aggregates;
import app.dodb.smd.aggregate.AggregatesConfigurer;
import app.dodb.smd.aggregate.SnapshotStore;
import app.dodb.smd.aggregate.SnapshotStore.Snapshot;
import app.dodb.smd.aggregate.Snapshots;
import app.dodb.smd.api.command.CommandGateway;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.ConnectionProvider;
import app.dodb.smd.api.framework.TransactionProvider;
import app.dodb.smd.api.message.MessageId;
import app.dodb.smd.eventstore.EventStore;
import app.dodb.smd.eventstore.storage.EventStorageException;
import app.dodb.smd.eventstore.storage.StoredEvent;
import app.dodb.smd.eventstore.storage.postgres.PostgresSnapshotStore;
import app.dodb.smd.spring.eventstore.aggregate.AggregateTestConfiguration;
import app.dodb.smd.spring.eventstore.aggregate.BankAccount;
import app.dodb.smd.spring.eventstore.aggregate.DepositMoneyCommand;
import app.dodb.smd.spring.eventstore.aggregate.MoneyDepositedEvent;
import app.dodb.smd.spring.eventstore.aggregate.OpenBankAccountCommand;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.util.Optional;
import java.util.UUID;

import static app.dodb.smd.spring.eventstore.EventStoreTestFixture.SCHEDULING_DISABLED;
import static app.dodb.smd.spring.eventstore.EventStoreTestFixture.eventStoreTestFixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AggregateSnapshotIntegrationTest {

    private static final UUID ID = UUID.randomUUID();
    private static final Subject ACCOUNT = new Subject("bank-account", ID.toString());

    @Test
    void send_snapshotAndTail_skipsOldPayloadsAndIncludesPendingEvents() {
        try (var fixture = start()) {
            var gateway = fixture.bean(CommandGateway.class);
            var snapshots = fixture.bean(SnapshotStore.class);
            gateway.send(new OpenBankAccountCommand(ID));
            assertThat(snapshots.load(ACCOUNT, BankAccount.State.class)).isEmpty();
            gateway.send(new DepositMoneyCommand(ID, 30));
            var second = fixture.storedEvents().getLast();
            assertThat(snapshots.load(ACCOUNT, BankAccount.State.class))
                .contains(new Snapshot<>(new BankAccount.State(ID, 30), 2, second.eventId()));
            gateway.send(new DepositMoneyCommand(ID, 5));
            new JdbcTemplate(fixture.bean(DataSource.class)).update("UPDATE smd_event_store SET event_type = 'unreadable' WHERE subject_version <= 2");

            var accounts = fixture.bean(Aggregates.class).repository(BankAccount.class, BankAccount.State.class);
            long balance = fixture.bean(TransactionProvider.class).doInTransaction(() -> {
                gateway.send(new DepositMoneyCommand(ID, 5));
                assertThat(gateway.send(new DepositMoneyCommand(ID, 2))).isEqualTo(ID);
                return accounts.update(ID, account -> account.state().balance());
            });

            assertThat(balance).isEqualTo(42L);
            var events = fixture.storedEvents();
            assertThat(events).extracting(StoredEvent::subjectVersion)
                .containsExactly(Optional.of(1L), Optional.of(2L), Optional.of(3L), Optional.of(4L), Optional.of(5L));
            assertThat(snapshots.load(ACCOUNT, BankAccount.State.class))
                .contains(new Snapshot<>(new BankAccount.State(ID, 40), 4, events.get(3).eventId()));
        }
    }

    @Test
    void update_batchCrossesInterval_snapshotsOnlyTheFinalState() {
        try (var fixture = start()) {
            var accounts = fixture.bean(Aggregates.class).repository(BankAccount.class, BankAccount.State.class);
            fixture.bean(CommandGateway.class).send(new OpenBankAccountCommand(ID));

            accounts.update(ID, account -> account.apply(new MoneyDepositedEvent(ID, 40), new MoneyDepositedEvent(ID, 2)));

            assertThat(fixture.bean(SnapshotStore.class).load(ACCOUNT, BankAccount.State.class))
                .contains(new Snapshot<>(new BankAccount.State(ID, 42), 3, fixture.storedEvents().getLast().eventId()));
        }
    }

    @Test
    void send_snapshotFromAnotherStream_replaysOriginalHistory() {
        try (var fixture = start()) {
            var gateway = fixture.bean(CommandGateway.class);
            gateway.send(new OpenBankAccountCommand(ID));
            fixture.bean(SnapshotStore.class).save(ACCOUNT, new Snapshot<>(new BankAccount.State(ID, 100), 1, MessageId.generate()));

            var id = gateway.send(new DepositMoneyCommand(ID, 42));

            assertThat(id).isEqualTo(ID);
            long balance = fixture.bean(Aggregates.class).repository(BankAccount.class, BankAccount.State.class)
                .update(ID, account -> account.state().balance());
            assertThat(balance).isEqualTo(42L);
        }
    }

    @Test
    void save_olderSnapshotOrDifferentRevision_preservesLatestCompatibleSnapshot() {
        try (var fixture = start()) {
            var gateway = fixture.bean(CommandGateway.class);
            gateway.send(new OpenBankAccountCommand(ID));
            gateway.send(new DepositMoneyCommand(ID, 40));
            var snapshots = fixture.bean(SnapshotStore.class);
            var latest = snapshots.load(ACCOUNT, BankAccount.State.class).orElseThrow();
            var changedFormat = new PostgresSnapshotStore(fixture.bean(ConnectionProvider.class), fixture.bean(JsonMapper.class), 2);

            snapshots.save(ACCOUNT, new Snapshot<>(new BankAccount.State(ID, 0), 1, fixture.storedEvents().getFirst().eventId()));

            assertThat(snapshots.load(ACCOUNT, BankAccount.State.class)).contains(latest);
            assertThat(changedFormat.load(ACCOUNT, BankAccount.State.class)).isEmpty();
        }
    }

    @Test
    void send_snapshotWriteFails_rollsBackTheStreamAppend() {
        try (var fixture = start()) {
            var gateway = fixture.bean(CommandGateway.class);
            gateway.send(new OpenBankAccountCommand(ID));
            new JdbcTemplate(fixture.bean(DataSource.class)).execute("ALTER TABLE smd_aggregate_snapshot ADD CHECK (subject_version > 2)");

            assertThatThrownBy(() -> gateway.send(new DepositMoneyCommand(ID, 42)))
                .isInstanceOf(EventStorageException.class)
                .hasMessageContaining("Failed to save snapshot")
                .hasMessageContaining(ID.toString());

            assertThat(fixture.storedEvents()).hasSize(1);
            assertThat(fixture.bean(SnapshotStore.class).load(ACCOUNT, BankAccount.State.class)).isEmpty();
        }
    }

    private EventStoreTestFixture start() {
        return eventStoreTestFixture()
            .configuration(AggregateTestConfiguration.class)
            .configuration(SnapshotConfiguration.class)
            .properties(SCHEDULING_DISABLED)
            .start();
    }

    static class SnapshotConfiguration {

        @Bean
        SnapshotStore snapshots(ConnectionProvider connections, JsonMapper mapper, DataSource dataSource) {
            new ResourceDatabasePopulator(new ClassPathResource("db/smd/snapshot-schema.sql")).execute(dataSource);
            return new PostgresSnapshotStore(connections, mapper, 1);
        }

        @Bean
        AggregatesConfigurer accounts(EventStore events, SnapshotStore snapshots) {
            return spec -> spec
                .aggregate(BankAccount.class).eventSourced(events, Snapshots.in(snapshots).every(2))
                .anyAggregate().eventSourced(events);
        }
    }
}
