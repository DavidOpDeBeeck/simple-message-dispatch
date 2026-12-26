package app.dodb.smd.spring.eventstore;

import app.dodb.smd.aggregate.AggregateNotFoundException;
import app.dodb.smd.aggregate.AggregateStateStore;
import app.dodb.smd.aggregate.Aggregates;
import app.dodb.smd.aggregate.AggregatesConfigurer;
import app.dodb.smd.aggregate.ConcurrentAggregateChangeException;
import app.dodb.smd.aggregate.postgres.PostgresAggregateStateStore;
import app.dodb.smd.api.command.CommandGateway;
import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.event.delivery.EventDelivery;
import app.dodb.smd.api.event.delivery.EventSink;
import app.dodb.smd.api.framework.TransactionProvider;
import app.dodb.smd.eventstore.EventStore;
import app.dodb.smd.eventstore.storage.StoredEvent;
import app.dodb.smd.spring.EventBusSpecCustomizer;
import app.dodb.smd.spring.SpringConnectionProvider;
import app.dodb.smd.spring.eventstore.aggregate.AggregateTestConfiguration;
import app.dodb.smd.spring.eventstore.aggregate.AuditLog;
import app.dodb.smd.spring.eventstore.aggregate.BankAccount;
import app.dodb.smd.spring.eventstore.aggregate.BankAccountOpenedEvent;
import app.dodb.smd.spring.eventstore.aggregate.DepositMoneyCommand;
import app.dodb.smd.spring.eventstore.aggregate.MoneyDepositedEvent;
import app.dodb.smd.spring.eventstore.aggregate.OpenAuditedAccountCommand;
import app.dodb.smd.spring.eventstore.aggregate.OpenBankAccountCommand;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.util.Optional;
import java.util.UUID;

import static app.dodb.smd.spring.eventstore.EventStoreTestFixture.SCHEDULING_DISABLED;
import static app.dodb.smd.spring.eventstore.EventStoreTestFixture.eventStoreTestFixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.boot.WebApplicationType.NONE;

class StateStoredAggregateIntegrationTest {

    private static final UUID ID = UUID.randomUUID();
    private static final Subject ACCOUNT = new Subject("bank-account", ID.toString());

    @Test
    void send_withoutEventStore_syncReactionCanUpdateNewState() {
        try (var context = start()) {
            var gateway = context.getBean(CommandGateway.class);
            context.getBean(Reaction.class).deposit = 40;

            var id = gateway.send(new OpenBankAccountCommand(ID));

            assertThat(id).isEqualTo(ID);
            assertThat(context.getBeansOfType(EventStore.class)).isEmpty();
            assertThat(gateway.send(new DepositMoneyCommand(ID, 2))).isEqualTo(ID);
            assertThat(context.getBean(AggregateStateStore.class).load(ACCOUNT, BankAccount.State.class))
                .contains(new AggregateStateStore.StoredState<>(new BankAccount.State(ID, 42), 3));
        }
    }

    @Test
    void send_reactionFails_rollsBackStateAndPreservesFailure() {
        try (var context = start()) {
            var gateway = context.getBean(CommandGateway.class);
            var failure = new IllegalStateException("Rejected by listener");
            context.getBean(Reaction.class).failure = failure;

            assertThatThrownBy(() -> gateway.send(new OpenBankAccountCommand(ID))).isSameAs(failure);

            assertThatThrownBy(() -> gateway.send(new DepositMoneyCommand(ID, 2))).isInstanceOf(AggregateNotFoundException.class);
        }
    }

    @Test
    void send_duplicateCreation_rejectsBeforePublishing() {
        try (var context = start()) {
            var gateway = context.getBean(CommandGateway.class);
            gateway.send(new OpenBankAccountCommand(ID));

            assertThatThrownBy(() -> gateway.send(new OpenBankAccountCommand(ID)))
                .isInstanceOfSatisfying(ConcurrentAggregateChangeException.class, failure -> assertThat(failure.expectedVersion()).isZero());

            assertThat(context.getBean(Reaction.class).opened).isEqualTo(1);
        }
    }

    @Test
    void update_committedChangeAfterLoad_rejectsStaleWrite() {
        try (var context = start()) {
            var gateway = context.getBean(CommandGateway.class);
            var transactions = context.getBean(TransactionProvider.class);
            var accounts = context.getBean(Aggregates.class).repository(BankAccount.class);
            gateway.send(new OpenBankAccountCommand(ID));

            assertThatThrownBy(() -> accounts.update(ID, account -> {
                transactions.doInNewTransaction(() -> gateway.send(new DepositMoneyCommand(ID, 40)));
                return account.apply(new MoneyDepositedEvent(ID, 10));
            })).isInstanceOfSatisfying(ConcurrentAggregateChangeException.class, failure -> assertThat(failure.expectedVersion()).isEqualTo(1));

            assertThat(gateway.send(new DepositMoneyCommand(ID, 2))).isEqualTo(ID);
            assertThat(context.getBean(AggregateStateStore.class).load(ACCOUNT, BankAccount.State.class))
                .contains(new AggregateStateStore.StoredState<>(new BankAccount.State(ID, 42), 3));
        }
    }

    @Test
    void update_multipleEvents_writesOnceAndSkipsReadOnlyCommands() {
        try (var context = start()) {
            var accounts = context.getBean(Aggregates.class).repository(BankAccount.class, BankAccount.State.class);
            context.getBean(CommandGateway.class).send(new OpenBankAccountCommand(ID));

            accounts.update(ID, account -> account.apply(new MoneyDepositedEvent(ID, 40), new MoneyDepositedEvent(ID, 2)));

            var balance = accounts.update(ID, account -> account.state().balance());
            assertThat(balance).isEqualTo(42);
            assertThat(context.getBean(AggregateStateStore.class).load(ACCOUNT, BankAccount.State.class))
                .contains(new AggregateStateStore.StoredState<>(new BankAccount.State(ID, 42), 2));
        }
    }

    @Test
    void send_mixedPersistence_publishesStateChangesAsOrdinaryEvents() {
        try (var fixture = eventStoreTestFixture()
            .configuration(AggregateTestConfiguration.class)
            .configuration(Mixed.class)
            .properties(SCHEDULING_DISABLED)
            .start()) {
            new ResourceDatabasePopulator(new ClassPathResource("db/smd/aggregate-state-schema.sql")).execute(fixture.bean(DataSource.class));
            var gateway = fixture.bean(CommandGateway.class);
            gateway.send(new OpenBankAccountCommand(ID));
            gateway.send(new OpenAuditedAccountCommand(ID));

            var id = gateway.send(new DepositMoneyCommand(ID, 42));

            assertThat(id).isEqualTo(ID);
            long balance = fixture.bean(Aggregates.class).repository(BankAccount.class, BankAccount.State.class)
                .update(ID, account -> account.state().balance());
            assertThat(balance).isEqualTo(42);
            assertThat(fixture.storedEvents()).extracting(StoredEvent::subject, StoredEvent::subjectVersion)
                .containsExactly(
                    tuple(Optional.of(ACCOUNT), Optional.empty()),
                    tuple(Optional.of(new Subject("audited-account", ID.toString())), Optional.of(1L)),
                    tuple(Optional.of(ACCOUNT), Optional.empty()));
            assertThat(fixture.bean(EventStore.class).loadSubjectStream(ACCOUNT)).isEmpty();
        }
    }

    private ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(Standalone.class, AggregateTestConfiguration.class)
            .web(NONE)
            .run("--spring.datasource.url=jdbc:tc:postgresql:18-alpine:///smd?TC_INITSCRIPT=db/smd/aggregate-state-schema.sql");
    }

    @EnableAutoConfiguration
    static class Standalone {

        @Bean
        AggregateStateStore states(DataSource dataSource, TransactionProvider transactions, JsonMapper mapper) {
            return new PostgresAggregateStateStore(new SpringConnectionProvider(dataSource), transactions, mapper);
        }

        @Bean
        AggregatesConfigurer accounts(AggregateStateStore states) {
            return AggregatesConfigurer.stateStored(states);
        }

        @Bean
        Reaction reaction(ObjectProvider<CommandGateway> gateway) {
            return new Reaction(gateway);
        }

        @Bean
        EventBusSpecCustomizer reactions(Reaction reaction) {
            return spec -> spec.sinks(reaction);
        }
    }

    static class Mixed {

        @Bean
        AggregatesConfigurer accounts(DataSource dataSource, TransactionProvider transactions, JsonMapper mapper, EventStore events) {
            var states = new PostgresAggregateStateStore(new SpringConnectionProvider(dataSource), transactions, mapper);
            return spec -> spec.aggregate(BankAccount.class).stateStored(states).anyAggregate().eventSourced(events);
        }

        @Bean
        AuditLog auditLog() {
            return entry -> {};
        }
    }

    static class Reaction implements EventSink {

        private final ObjectProvider<CommandGateway> gateway;
        private int opened;
        private int deposit;
        private RuntimeException failure;

        Reaction(ObjectProvider<CommandGateway> gateway) {
            this.gateway = gateway;
        }

        @Override
        public EventDelivery delivery() {
            return EventDelivery.SYNC;
        }

        @Override
        public <E extends Event> void send(EventMessage<E> message) {
            if (!(message.payload() instanceof BankAccountOpenedEvent event)) {
                return;
            }
            opened++;
            if (failure != null) {
                throw failure;
            }
            if (deposit > 0) {
                gateway.getObject().send(new DepositMoneyCommand(event.accountId(), deposit));
            }
        }
    }
}
