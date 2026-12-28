package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.event.SubjectId;
import app.dodb.smd.api.metadata.MetadataFactory;
import app.dodb.smd.api.metadata.principal.SimplePrincipalProvider;
import app.dodb.smd.api.metadata.time.SystemTimeProvider;
import app.dodb.smd.test.NoOpTransactionProvider;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AggregateRepositoryTest {

    private static final UUID TICKET_ID = UUID.fromString("5b0c1f9e-8e07-4a40-9d2b-0f6f3b7f1c11");
    private static final UUID OTHER_TICKET_ID = UUID.fromString("0d7f6a52-3c3a-4a8e-a5e4-8f0f5e8f9a22");

    private final InMemoryPersistence<?> persistence = new InMemoryPersistence<>(AggregateModel.inspect(Ticket.class));
    private final AggregateRepository<?> tickets = persistence.repository;

    @Test
    void create_calledTwice_failsWithoutAppending() {
        assertThatThrownBy(() -> tickets.create(creator -> {
            creator.create(new TicketOpenedEvent(TICKET_ID, "Title"));
            creator.create(new TicketOpenedEvent(OTHER_TICKET_ID, "Other"));
        }))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("only be called once");

        assertThat(events()).isEmpty();
    }

    @Test
    void create_creatorUsedAfterCallback_failsWithoutAppendingMoreEvents() {
        var retained = new AtomicReference<AggregateCreator<?, Event, Event>>();
        tickets.create(creator -> {
            retained.set(creator);
            creator.create(new TicketOpenedEvent(TICKET_ID, "Title"));
        });

        assertThatThrownBy(() -> retained.get().create(new TicketOpenedEvent(OTHER_TICKET_ID, "Other")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("while it runs");

        assertThat(events()).hasSize(1);
    }

    @Test
    void create_contextUsedAfterCallback_failsWithoutAppendingMoreEvents() {
        var retained = new AtomicReference<AggregateContext<?, Event>>();
        tickets.create(creator -> retained.set(creator.create(new TicketOpenedEvent(TICKET_ID, "Title"))));

        assertThatThrownBy(() -> retained.get().apply(new TicketAssignedEvent(TICKET_ID, "alice")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("while it runs");

        assertThat(events()).hasSize(1);
    }

    @Test
    void create_multipleEvents_returnsUpdatedStateAndAppendsInOrder() {
        var opened = new TicketOpenedEvent(TICKET_ID, "Title");
        var assigned = new TicketAssignedEvent(TICKET_ID, "alice");

        var state = tickets.create(creator -> creator.create(opened).apply(assigned));

        assertThat(state).isEqualTo(new Ticket.State(TICKET_ID, "alice"));
        var subject = new Subject("ticket", TICKET_ID.toString());
        assertThat(persistence.changes.getFirst().events()).allSatisfy(event -> assertThat(event.subject()).contains(subject));
        assertThat(events()).containsExactly(opened, assigned);
    }

    @Test
    void create_missingSubject_failsWithoutSaving() {
        assertThatThrownBy(() -> tickets.create(creator -> creator.create(new TicketOpenedEvent(null, "Title"))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("@SubjectId")
            .hasMessageContaining(TicketOpenedEvent.class.getName());

        assertThat(persistence.changes).isEmpty();
    }

    @Test
    void create_subjectDiffersFromCreatedState_failsWithoutSaving() {
        var event = new TicketImportedEvent(TICKET_ID, OTHER_TICKET_ID);

        assertThatThrownBy(() -> tickets.create(creator -> creator.create(event)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(TICKET_ID.toString())
            .hasMessageContaining(OTHER_TICKET_ID.toString());

        assertThat(persistence.changes).isEmpty();
    }

    @Test
    void create_noEvents_failsWithoutAppending() {
        assertThatThrownBy(() -> tickets.create(creator -> {}))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no events were applied")
            .hasMessageContaining(Ticket.class.getName());

        assertThat(events()).isEmpty();
    }

    @Test
    void create_existingTicket_preservesOriginalStream() {
        var opened = new TicketOpenedEvent(TICKET_ID, "Title");
        tickets.create(creator -> creator.create(opened));

        assertThatThrownBy(() -> tickets.create(creator -> creator.create(new TicketOpenedEvent(TICKET_ID, "Other"))))
            .isInstanceOf(ConcurrentAggregateChangeException.class)
            .hasMessageContaining(TICKET_ID.toString());

        assertThat(events()).containsExactly(opened);
    }

    @Test
    void update_existingTicket_savesChangeAtLoadedVersion() {
        var opened = new TicketOpenedEvent(TICKET_ID, "Title");
        var assigned = new TicketAssignedEvent(TICKET_ID, "alice");
        tickets.create(creator -> creator.create(opened));

        var state = tickets.update(TICKET_ID, ticket -> ticket.apply(assigned).state());

        var change = persistence.changes.getLast();
        assertThat(change.subject()).isEqualTo(new Subject("ticket", TICKET_ID.toString()));
        assertThat(change.expectedVersion()).isEqualTo(1);
        assertThat(change.state()).isEqualTo(state);
        assertThat(state).isEqualTo(new Ticket.State(TICKET_ID, "alice"));
        assertThat(events()).containsExactly(opened, assigned);
    }

    @Test
    void update_unhandledEvent_appendsWithoutChangingState() {
        var opened = new TicketOpenedEvent(TICKET_ID, "Title");
        var initial = tickets.create(creator -> creator.create(opened));
        var viewed = new TicketViewedEvent();

        var state = tickets.update(TICKET_ID, ticket -> ticket.apply(viewed).state());

        assertThat(state).isEqualTo(initial);
        assertThat(events()).containsExactly(opened, viewed);
    }

    @Test
    void update_missingTicket_reportsAggregateAndId() {
        assertThatThrownBy(() -> tickets.update(TICKET_ID, AggregateContext::state))
            .isInstanceOf(AggregateNotFoundException.class)
            .hasMessageContaining("ticket")
            .hasMessageContaining(TICKET_ID.toString());
    }

    @Test
    void update_repeatedCreation_discardsEntireBatch() {
        var opened = new TicketOpenedEvent(TICKET_ID, "Title");
        tickets.create(creator -> creator.create(opened));

        assertThatThrownBy(() -> tickets.update(TICKET_ID, ticket -> ticket
            .apply(new TicketAssignedEvent(TICKET_ID, "alice"))
            .apply(opened)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("a creation event cannot be applied to existing state");

        assertThat(events()).containsExactly(opened);
    }

    @Test
    void update_eventDeclaresAnotherSubject_usesAggregateSubject() {
        tickets.create(creator -> creator.create(new TicketOpenedEvent(TICKET_ID, "Title")));
        var assigned = new TicketAssignedEvent(OTHER_TICKET_ID, "alice");

        tickets.update(TICKET_ID, ticket -> ticket.apply(assigned));

        var change = persistence.changes.getLast();
        assertThat(change.subject()).isEqualTo(new Subject("ticket", TICKET_ID.toString()));
        assertThat(change.events().getFirst().subject()).contains(change.subject());
    }

    @Test
    void update_noEvents_returnsResultWithoutSaving() {
        var initial = tickets.create(creator -> creator.create(new TicketOpenedEvent(TICKET_ID, "Title")));

        var state = tickets.update(TICKET_ID, AggregateContext::state);

        assertThat(state).isEqualTo(initial);
        assertThat(persistence.changes).hasSize(1);
    }

    @Test
    void update_callbackFails_preservesFailureAndDiscardsChanges() {
        var opened = new TicketOpenedEvent(TICKET_ID, "Title");
        tickets.create(creator -> creator.create(opened));
        var failure = new IllegalStateException("Assignment failed");

        assertThatThrownBy(() -> tickets.update(TICKET_ID, ticket -> {
            ticket.apply(new TicketAssignedEvent(TICKET_ID, "alice"));
            throw failure;
        })).isSameAs(failure);

        assertThat(events()).containsExactly(opened);
    }

    private List<Event> events() {
        return persistence.changes.stream()
            .flatMap(change -> change.events().stream())
            .<Event>map(EventMessage::payload)
            .toList();
    }

    private static class InMemoryPersistence<S extends Record> implements AggregatePersistence<S> {

        private final Map<Subject, AggregateStateVersion<S>> states = new HashMap<>();
        private final List<AggregateChange<S>> changes = new ArrayList<>();
        private final AggregateRepository<S> repository;

        InMemoryPersistence(AggregateModel<S> model) {
            var metadata = new MetadataFactory(new SimplePrincipalProvider(), new SystemTimeProvider());
            repository = new AggregateRepository<>(model, this, new NoOpTransactionProvider(), metadata);
        }

        @Override
        public Optional<AggregateStateVersion<S>> load(Subject subject) {
            return Optional.ofNullable(states.get(subject));
        }

        @Override
        public void save(AggregateChange<S> change) {
            var version = load(change.subject()).map(AggregateStateVersion::version).orElse(0L);
            if (version != change.expectedVersion()) {
                throw new ConcurrentAggregateChangeException(change.subject(), change.expectedVersion());
            }
            states.put(change.subject(), new AggregateStateVersion<>(change.state(), version + 1));
            changes.add(change);
        }
    }

    record TicketOpenedEvent(@SubjectId("ticket") UUID ticketId, String title) implements Event {
    }

    record TicketImportedEvent(@SubjectId("ticket") UUID originalId, UUID ticketId) implements Event {
    }

    record TicketAssignedEvent(@SubjectId("ticket") UUID ticketId, String assignee) implements Event {
    }

    record TicketViewedEvent() implements Event {
    }

    @Aggregate("ticket")
    static class Ticket {

        @AggregateState
        record State(@AggregateId UUID ticketId, String assignee) {

            @AggregateEventHandler
            static State on(TicketOpenedEvent event) {
                return new State(event.ticketId(), null);
            }

            @AggregateEventHandler
            static State on(TicketImportedEvent event) {
                return new State(event.ticketId(), null);
            }

            @AggregateEventHandler
            State on(TicketAssignedEvent event) {
                return new State(ticketId, event.assignee());
            }
        }
    }
}
