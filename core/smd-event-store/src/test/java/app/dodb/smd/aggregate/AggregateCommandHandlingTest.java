package app.dodb.smd.aggregate;

import app.dodb.smd.aggregate.SnapshotStore.Snapshot;
import app.dodb.smd.api.command.AnnotatedCommandHandler;
import app.dodb.smd.api.command.Command;
import app.dodb.smd.api.command.CommandHandler;
import app.dodb.smd.api.command.CommandMessage;
import app.dodb.smd.api.command.bus.CommandBus;
import app.dodb.smd.api.command.bus.CommandBusSpec;
import app.dodb.smd.api.event.AnnotatedEventHandler;
import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventHandler;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.ProcessingGroup;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.event.bus.EventBus;
import app.dodb.smd.api.event.bus.EventBusSpec;
import app.dodb.smd.api.framework.ObjectCreator;
import app.dodb.smd.api.framework.Provider;
import app.dodb.smd.api.framework.SingletonProvider;
import app.dodb.smd.api.message.MessageId;
import app.dodb.smd.api.metadata.Metadata;
import app.dodb.smd.api.metadata.MetadataFactory;
import app.dodb.smd.api.metadata.principal.SimplePrincipalProvider;
import app.dodb.smd.api.metadata.time.SystemTimeProvider;
import app.dodb.smd.eventstore.DeferringTransactionProvider;
import app.dodb.smd.eventstore.EventStore;
import app.dodb.smd.eventstore.EventStoreConfig;
import app.dodb.smd.eventstore.storage.StoredEvent;
import app.dodb.smd.eventstore.storage.inmemory.InMemoryEventSequenceStore;
import app.dodb.smd.eventstore.storage.inmemory.InMemoryEventStorage;
import app.dodb.smd.eventstore.storage.inmemory.InMemoryTokenStore;
import app.dodb.smd.serialization.ClassNameEventTypeResolver;
import app.dodb.smd.serialization.EventSerializer;
import app.dodb.smd.serialization.jackson.JacksonEventSerializer.EventSerializationException;
import app.dodb.smd.serialization.jackson.JacksonEventSerializer;
import app.dodb.smd.serialization.jackson.SMDJacksonModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static app.dodb.smd.eventstore.EventStoreMetadata.SUBJECT_VERSION;
import static app.dodb.smd.eventstore.EventStoreMetadata.subjectVersion;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class AggregateCommandHandlingTest {

    private static final UUID TICKET_ID = UUID.fromString("5b0c1f9e-8e07-4a40-9d2b-0f6f3b7f1c11");
    private static final UUID OTHER_TICKET_ID = UUID.fromString("0d7f6a52-3c3a-4a8e-a5e4-8f0f5e8f9a22");
    private static final UUID ORDER_ID = UUID.fromString("3e9a7c41-6b2d-4f80-9c15-7d4e2a8b6f33");

    private final InMemoryEventStorage eventStorage = new InMemoryEventStorage();
    private final EventSerializer eventSerializer = new JacksonEventSerializer(JsonMapper.builder().addModule(new SMDJacksonModule()).build(), new ClassNameEventTypeResolver(), List.of());
    private final DeferringTransactionProvider transactionProvider = new DeferringTransactionProvider();
    private final TestTicketProjection projection = new TestTicketProjection();
    private final ConfirmPlacedOrderPolicy policy = new ConfirmPlacedOrderPolicy();
    private final EventStore eventStore = new EventStore(EventStoreConfig.withDefaults()
        .transactionProvider(transactionProvider)
        .eventStorage(eventStorage)
        .eventSerializer(eventSerializer)
        .tokenStore(new InMemoryTokenStore())
        .eventSequenceStore(new InMemoryEventSequenceStore())
        .build());
    private final StubObjectCreator objectCreator = new StubObjectCreator(Map.of(TitleFormatter.class, new UpperCaseTitleFormatter()));
    private final CommandBus commandBus = commandBus(TestTicket.class);

    @AfterEach
    void closeEventStore() {
        eventStore.close();
    }

    @Test
    void from_missingContext_failsDuringDiscovery() {
        assertThatThrownBy(() -> commandBus(MissingContext.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("exactly one AggregateCreator or AggregateContext")
            .hasMessageContaining(MissingContext.class.getName() + "#handle");
    }

    @Test
    void from_creatorAndContext_failsDuringDiscovery() {
        assertThatThrownBy(() -> commandBus(BothContexts.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("exactly one AggregateCreator or AggregateContext")
            .hasMessageContaining(BothContexts.class.getName() + "#handle");
    }

    @Test
    void from_twoCreators_failsDuringDiscovery() {
        assertThatThrownBy(() -> commandBus(DuplicateCreator.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("exactly one AggregateCreator or AggregateContext")
            .hasMessageContaining(DuplicateCreator.class.getName() + "#handle");
    }

    @Test
    void from_creationHandlerReturningId_failsDuringDiscovery() {
        assertThatThrownBy(() -> commandBus(ReturningCreator.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("expected return type AggregateContext")
            .hasMessageContaining(ReturningCreator.class.getName() + "#handle");
    }

    @Test
    void from_creationEventWithInstanceTransition_rejectsHandler() {
        assertThatThrownBy(() -> commandBus(WrongCreationEvent.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("static creation")
            .hasMessageContaining(TestTicketAssignedEvent.class.getName());
    }

    @Test
    void from_changeEventWithStaticTransition_rejectsHandler() {
        assertThatThrownBy(() -> commandBus(WrongChangeEvent.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("instance update")
            .hasMessageContaining(TestTicketOpenedEvent.class.getName());
    }

    @Test
    void from_returnContextWithDifferentEventType_rejectsHandler() {
        assertThatThrownBy(() -> commandBus(MismatchedReturn.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("expected return type AggregateContext")
            .hasMessageContaining(TestTicketAssignedEvent.class.getName())
            .hasMessageContaining(MismatchedReturn.class.getName());
    }

    @Test
    void from_updatingCommandNotReturningAggregateId_rejectsHandler() {
        assertThatThrownBy(() -> commandBus(WrongUpdateId.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must return the @AggregateId")
            .hasMessageContaining(DescribeById.class.getName());
    }

    @Test
    void from_wrongContextState_failsDuringDiscovery() {
        assertThatThrownBy(() -> commandBus(WrongContext.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected AggregateCreator with state")
            .hasMessageContaining(WrongContext.State.class.getName());
    }

    @Test
    void from_incompleteSealedEventFamily_reportsMissingTransition() {
        assertThatThrownBy(() -> commandBus(MissingTransition.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Missing @AggregateEventHandler")
            .hasMessageContaining(Closed.class.getName());
    }

    @Test
    void send_explicitAndFallbackStores_appendEachBatchOnlyToItsOwner() {
        var otherStorage = new InMemoryEventStorage();
        try (var other = new EventStore(EventStoreConfig.withDefaults()
            .transactionProvider(transactionProvider)
            .eventStorage(otherStorage)
            .eventSerializer(eventSerializer)
            .tokenStore(new InMemoryTokenStore())
            .eventSequenceStore(new InMemoryEventSequenceStore())
            .build())) {
            var publisher = EventBusSpec.withDefaults()
                .sinks(eventStore.inlet(), other.inlet())
                .processingGroups(() -> AnnotatedEventHandler.from(projection))
                .create();
            var aggregates = new Aggregates(spec -> spec
                .anyAggregate().eventSourced(eventStore)
                .aggregate(TestTicket.class).eventSourced(other),
                publisher, new MetadataFactory(new SimplePrincipalProvider(), new SystemTimeProvider()));
            var bus = CommandBusSpec.withDefaults()
                .commandHandlers(() -> AnnotatedAggregateCommandHandler.from(aggregates.repository(TestTicket.class), objectCreator)
                    .and(AnnotatedAggregateCommandHandler.from(aggregates.repository(TestOrder.class), objectCreator)))
                .create();

            bus.send(new OpenTestTicketCommand(TICKET_ID, "Title"));
            bus.send(new AssignTestTicketCommand(TICKET_ID, "alice"));
            bus.send(new PlaceTestOrderCommand(ORDER_ID));

            assertThat(eventStorage.events()).extracting(StoredEvent::subject)
                .containsExactly(Optional.of(new Subject("test-order", ORDER_ID.toString())));
            assertThat(otherStorage.events()).extracting(StoredEvent::subjectVersion).containsExactly(Optional.of(1L), Optional.of(2L));
            assertThat(projection.events()).containsExactly(new TestTicketOpenedEvent(TICKET_ID, "Title"), new TestTicketAssignedEvent(TICKET_ID, "alice"));
        }
    }

    @Test
    void every_zeroInterval_reportsInvalidInterval() {
        assertThatThrownBy(() -> Snapshots.in(new TicketSnapshots()).every(0))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Snapshot interval")
            .hasMessageContaining("0");
    }

    @Test
    void update_eventOnlyTrigger_savesFinalStateAndLastEventOfBatch() {
        var store = new TicketSnapshots();
        var tickets = snapshottingTickets(Snapshots.in(store).on(TestTicketAssignedEvent.class));
        tickets.create(creator -> creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title")));
        assertThat(store.writes).isZero();

        tickets.update(TICKET_ID, ticket -> {
            ticket.apply(new TestTicketAssignedEvent(TICKET_ID, "alice"));
            return ticket.apply(new TestTicketResolvedEvent(TICKET_ID, "Done"));
        });

        assertThat(store.writes).isOne();
        assertThat(store.saved).isEqualTo(new Snapshot<>(new TestTicket.State(TICKET_ID, TestTicketStatus.RESOLVED, "alice"),
            3, eventStorage.events().getLast().eventId()));
    }

    @Test
    void update_intervalAndMilestonesCoincide_writesOnlyOnce() {
        var store = new TicketSnapshots();
        var tickets = snapshottingTickets(Snapshots.in(store).when(batch ->
            batch.every(2) || batch.on(TestTicketAssignedEvent.class) || batch.on(TestTicketResolvedEvent.class)));
        tickets.create(creator -> creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title")));

        tickets.update(TICKET_ID, ticket -> {
            ticket.apply(new TestTicketAssignedEvent(TICKET_ID, "alice"));
            return ticket.apply(new TestTicketResolvedEvent(TICKET_ID, "Done"));
        });

        assertThat(store.writes).isOne();
        assertThat(store.saved.version()).isEqualTo(3);
    }

    @Test
    void update_earlySnapshot_keepsOriginalIntervalBoundaries() {
        var store = new TicketSnapshots();
        var tickets = snapshottingTickets(Snapshots.in(store).when(batch ->
            batch.every(3) || batch.on(TestTicketAssignedEvent.class)));
        tickets.create(creator -> creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title")));
        tickets.update(TICKET_ID, ticket -> ticket.apply(new TestTicketAssignedEvent(TICKET_ID, "alice")));
        assertThat(store.saved.version()).isEqualTo(2);

        tickets.update(TICKET_ID, ticket -> ticket.apply(new TestTicketResolvedEvent(TICKET_ID, "Done")));

        assertThat(store.writes).isEqualTo(2);
        assertThat(store.saved.version()).isEqualTo(3);
    }

    @Test
    void update_customCondition_receivesOnlyNewEventsAndFinalStateOnce() {
        var store = new TicketSnapshots();
        var batches = new ArrayList<Snapshots.Batch>();
        var tickets = snapshottingTickets(Snapshots.in(store).when(batch -> {
            batches.add(batch);
            return batch.previousVersion() > 0 && batch.state() instanceof TestTicket.State ticket && ticket.status() == TestTicketStatus.ASSIGNED;
        }));
        tickets.create(creator -> creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title")));
        assertThat(store.writes).isZero();

        tickets.update(TICKET_ID, ticket -> ticket.apply(new TestTicketAssignedEvent(TICKET_ID, "alice")));

        assertThat(batches).hasSize(2);
        var batch = batches.getLast();
        assertThat(batch.subject()).isEqualTo(new Subject("test-ticket", TICKET_ID.toString()));
        assertThat(batch.previousVersion()).isOne();
        assertThat(batch.version()).isEqualTo(2);
        assertThat(batch.events()).<Event>extracting(EventMessage::payload).containsExactly(new TestTicketAssignedEvent(TICKET_ID, "alice"));
        assertThat(store.writes).isOne();
    }

    @Test
    void update_readOnlyCommand_skipsCondition() {
        var store = new TicketSnapshots();
        var tickets = snapshottingTickets(Snapshots.in(store).when(batch -> {
            throw new AssertionError("Unexpected snapshot condition");
        }));
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Title"));

        var state = tickets.update(TICKET_ID, ticket -> ticket.state());

        assertThat(state.ticketId()).isEqualTo(TICKET_ID);
        assertThat(store.writes).isZero();
    }

    @Test
    void create_conditionThrows_preservesFailureWithoutPublishingOrSaving() {
        var store = new TicketSnapshots();
        var failure = new IllegalStateException("Condition failed");
        var tickets = snapshottingTickets(Snapshots.in(store).when(batch -> {
            throw failure;
        }));

        assertThatThrownBy(() -> tickets.create(creator -> creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title"))))
            .isSameAs(failure);

        assertThat(projection.events()).isEmpty();
        assertThat(eventStorage.events()).isEmpty();
        assertThat(store.writes).isZero();
    }

    @Test
    void snapshot_zeroVersion_reportsInvalidVersion() {
        var state = new TestTicket.State(TICKET_ID, TestTicketStatus.OPEN, null);

        assertThatThrownBy(() -> new Snapshot<>(state, 0, MessageId.generate()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("positive snapshot version")
            .hasMessageContaining("0");
    }

    @Test
    void update_snapshotForWrongId_rejectsBeforeApplyingMoreEvents() {
        var snapshots = new TicketSnapshots();
        var tickets = snapshottingTickets(snapshots);
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Title"));
        snapshots.saved = new Snapshot<>(new TestTicket.State(OTHER_TICKET_ID, TestTicketStatus.OPEN, null),
            1, eventStorage.events().getFirst().eventId());

        assertThatThrownBy(() -> tickets.update(TICKET_ID, ticket -> ticket.apply(new TestTicketAssignedEvent(TICKET_ID, "alice"))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Snapshot @AggregateId")
            .hasMessageContaining(TICKET_ID.toString());

        assertThat(eventStorage.events()).hasSize(1);
    }

    @Test
    void update_snapshotWithoutMatchingStream_cannotResurrectAnAggregate() {
        var snapshots = new TicketSnapshots();
        snapshots.saved = new Snapshot<>(new TestTicket.State(TICKET_ID, TestTicketStatus.OPEN, null), 1, MessageId.generate());
        var tickets = snapshottingTickets(snapshots);

        assertThatThrownBy(() -> tickets.update(TICKET_ID, ticket -> ticket.state()))
            .isInstanceOf(AggregateNotFoundException.class);

        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void update_snapshotDueButTransactionRollsBack_keepsPreviousSnapshotAndStream() {
        var snapshots = new TicketSnapshots();
        var tickets = snapshottingTickets(snapshots);
        tickets.create(creator -> creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title")));
        var previous = snapshots.saved;
        var failure = new IllegalStateException("Failed after update");

        assertThatThrownBy(() -> transactionProvider.doInTransaction(() -> {
            tickets.update(TICKET_ID, ticket -> ticket.apply(new TestTicketAssignedEvent(TICKET_ID, "alice")));
            throw failure;
        })).isSameAs(failure);

        assertThat(snapshots.saved).isNotNull().isSameAs(previous);
        assertThat(eventStorage.events()).hasSize(1);
    }

    private AggregateRepository<TestTicket.State> snapshottingTickets(SnapshotStore store) {
        return snapshottingTickets(Snapshots.every(1, store));
    }

    private AggregateRepository<TestTicket.State> snapshottingTickets(Snapshots snapshots) {
        var aggregates = new Aggregates(spec -> spec.anyAggregate().eventSourced(eventStore, snapshots),
            eventBus(), new MetadataFactory(new SimplePrincipalProvider(), new SystemTimeProvider()));
        return aggregates.repository(TestTicket.class, TestTicket.State.class);
    }

    private static class TicketSnapshots implements SnapshotStore {

        private Snapshot<?> saved;
        private int writes;

        @Override
        public <S extends Record> Optional<Snapshot<S>> load(Subject subject, Class<S> stateType) {
            return Optional.ofNullable(saved)
                .map(snapshot -> new Snapshot<>(stateType.cast(snapshot.state()), snapshot.version(), snapshot.lastEventId()));
        }

        @Override
        public void save(Subject subject, Snapshot<?> snapshot) {
            saved = snapshot;
            writes++;
        }
    }

    @Test
    void send_creationHandlerAppliesMultipleEvents_syncPolicySeesCompleteBatchAndAppendsNextVersion() {
        var orders = commandBus(TestOrder.class);
        policy.setCommandBus(orders);

        var id = orders.send(new PlaceConfirmedOrderCommand(ORDER_ID));

        assertThat(id).isEqualTo(ORDER_ID);
        assertThat(eventStorage.events()).extracting(StoredEvent::subjectVersion)
            .containsExactly(Optional.of(1L), Optional.of(2L), Optional.of(3L));
    }

    @Test
    void create_calledTwice_failsWithoutPublishing() {
        var tickets = aggregates().repository(TestTicket.class, TestTicket.State.class);

        assertThatThrownBy(() -> tickets.create(creator -> {
            creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title"));
            creator.create(new TestTicketOpenedEvent(OTHER_TICKET_ID, "Other"));
        }))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("only be called once");

        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void send_creationHandlerFailsAfterApplyingEvent_preservesFailureAndPublishesNothing() {
        var bus = commandBus(RejectedTicket.class);
        var failure = new IllegalStateException("Ticket rejected");

        assertThatThrownBy(() -> bus.send(new RejectTicketCommand(TICKET_ID, failure))).isSameAs(failure);

        assertThat(projection.events()).isEmpty();
        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void create_creatorUsedAfterHandler_failsWithoutPublishingMoreEvents() {
        var tickets = aggregates().repository(TestTicket.class, TestTicket.State.class);
        var retained = new AtomicReference<AggregateCreator<TestTicket.State, Event, Event>>();
        tickets.create(creator -> {
            retained.set(creator);
            creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title"));
        });

        assertThatThrownBy(() -> retained.get().create(new TestTicketOpenedEvent(OTHER_TICKET_ID, "Other")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("while it runs");

        assertThat(eventStorage.events()).hasSize(1);
    }

    @Test
    void create_contextUsedAfterHandler_failsWithoutPublishingMoreEvents() {
        var tickets = aggregates().repository(TestTicket.class, TestTicket.State.class);
        var retained = new AtomicReference<AggregateContext<TestTicket.State, Event>>();
        tickets.create(creator -> retained.set(creator.create(new TestTicketOpenedEvent(TICKET_ID, "Title"))));

        assertThatThrownBy(() -> retained.get().apply(new TestTicketAssignedEvent(TICKET_ID, "alice")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("while it runs");

        assertThat(eventStorage.events()).hasSize(1);
    }

    @Test
    void update_unsupportedEvent_failsWithoutAppending() {
        var tickets = aggregates().repository(TestTicket.class, TestTicket.State.class);
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Title"));

        assertThatThrownBy(() -> tickets.update(TICKET_ID, ticket -> ticket.apply(new TestOrderPlacedEvent(ORDER_ID))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Missing @AggregateEventHandler")
            .hasMessageContaining(TestOrderPlacedEvent.class.getName());

        assertThat(eventStorage.events()).hasSize(1);
    }

    @Test
    void update_repeatedCreation_failsWithoutAppending() {
        var tickets = aggregates().repository(TestTicket.class, TestTicket.State.class);
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Title"));

        assertThatThrownBy(() -> tickets.update(TICKET_ID, ticket -> ticket.apply(new TestTicketOpenedEvent(TICKET_ID, "Other"))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("instance update");

        assertThat(eventStorage.events()).hasSize(1);
    }

    @Test
    void send_creatingCommand_createsStreamAtVersionOneAndReturnsAggregateId() {
        UUID result = commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        assertThat(result).isEqualTo(TICKET_ID);
        assertThat(stream(TICKET_ID)).containsExactly(new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"));
        assertThat(eventStorage.events()).singleElement()
            .satisfies(stored -> {
                assertThat(stored.subject()).contains(new Subject("test-ticket", TICKET_ID.toString()));
                assertThat(stored.subjectVersion()).contains(1L);
            });
    }

    @Test
    void send_commandWithTargetAggregateId_replaysStreamBeforeHandling() {
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));
        commandBus.send(new AssignTestTicketCommand(TICKET_ID, "alice"));

        UUID result = commandBus.send(new ResolveTestTicketCommand(TICKET_ID, "Reset mail resent"));

        assertThat(result).isEqualTo(TICKET_ID);
        assertThat(stream(TICKET_ID)).containsExactly(
            new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"),
            new TestTicketAssignedEvent(TICKET_ID, "alice"),
            new TestTicketResolvedEvent(TICKET_ID, "Reset mail resent")
        );
    }

    @Test
    void send_creatingCommandForExistingAggregate_throwsConcurrentAggregateChange() {
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        assertThatThrownBy(() -> commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Opened twice")))
            .isInstanceOfSatisfying(ConcurrentAggregateChangeException.class, exception -> {
                assertThat(exception.aggregateId()).isEqualTo(TICKET_ID.toString());
                assertThat(exception.expectedVersion()).isZero();
            });

        assertThat(stream(TICKET_ID)).containsExactly(new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"));
    }

    @Test
    void send_handlerReturnsOtherContext_rejectsBeforePublishingOrSaving() {
        var bus = commandBus(OtherContext.class);
        bus.send(new OpenTestTicketCommand(TICKET_ID, "Title"));
        var tickets = aggregates().repository(OtherContext.class, OtherContext.State.class);
        var previous = tickets.update(TICKET_ID, context -> context);

        assertThatThrownBy(() -> bus.send(new ReturnPrevious(TICKET_ID, previous)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("another context")
            .hasMessageContaining(OtherContext.class.getName());

        assertThat(stream(TICKET_ID)).containsExactly(new TestTicketOpenedEvent(TICKET_ID, "Title"));
        assertThat(projection.events()).hasSize(1);
    }

    @Test
    void update_laterEventFails_discardsEntireBatch() {
        var tickets = aggregates().repository(TestTicket.class, TestTicket.State.class);
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Title"));

        assertThatThrownBy(() -> tickets.update(TICKET_ID, ticket -> ticket.apply(
            new TestTicketAssignedEvent(TICKET_ID, "alice"), new TestOrderPlacedEvent(ORDER_ID))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Missing @AggregateEventHandler");

        assertThat(stream(TICKET_ID)).containsExactly(new TestTicketOpenedEvent(TICKET_ID, "Title"));
        assertThat(projection.events()).hasSize(1);
    }

    @Test
    void send_creatingHandlerApplyingNoEvents_failsAndStoresNothing() {
        var eventlessCommandBus = commandBus(EventlessAggregate.class);

        assertThatThrownBy(() -> eventlessCommandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("return the AggregateContext for this command, found null")
            .hasMessageContaining(EventlessAggregate.class.getName());

        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void send_creatingHandlerNotAssigningAggregateId_failsAndStoresNothing() {
        var unassignedCommandBus = commandBus(AggregateNotAssigningId.class);

        assertThatThrownBy(() -> unassignedCommandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("@AggregateId is null after applying the creation events")
            .hasMessageContaining(AggregateNotAssigningId.class.getName());

        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void send_updatingCommand_returnsAggregateId() {
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        var id = commandBus.send(new AssignTestTicketCommand(TICKET_ID, "alice"));

        assertThat(id).isEqualTo(TICKET_ID);
    }

    @Test
    void send_aggregateEventHandlerWithMessageParameters_seesStoredMessageWhenAppliedAndReplayed() {
        var observedCommandBus = commandBus(ObservedTicket.class);
        observedCommandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        var tickets = aggregates().repository(ObservedTicket.class, ObservedTicket.State.class);
        String applied = tickets.update(TICKET_ID, ticket ->
            ObservedTicket.handle(new AssignTestTicketCommand(TICKET_ID, "alice"), ticket).state().lastApplied());

        var stored = storedMessages(TICKET_ID).getLast();
        assertThat(applied).isEqualTo(stored.messageId() + "@" + stored.metadata().timestamp());
        String replayed = tickets.update(TICKET_ID, ticket -> ticket.state().lastApplied());
        assertThat(replayed).isEqualTo(applied);
    }

    @Test
    void send_eventMatchingSeveralAggregateEventHandlers_appliesEachInOrder() {
        var orderedCommandBus = commandBus(OrderedTicket.class);
        orderedCommandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        String applied = aggregates().repository(OrderedTicket.class, OrderedTicket.State.class)
            .update(TICKET_ID, ticket -> ticket.state().applied());

        assertThat(applied).isEqualTo("opened, any");
    }

    @Test
    void send_handlersWithCollaborator_receiveItFromObjectCreator() {
        var collaboratingCommandBus = commandBus(CollaboratingTicket.class);
        collaboratingCommandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        var id = collaboratingCommandBus.send(new AssignTestTicketCommand(TICKET_ID, "alice"));

        assertThat(id).isEqualTo(TICKET_ID);
        assertThat(stream(TICKET_ID)).containsExactly(
            new TestTicketOpenedEvent(TICKET_ID, "CANNOT SIGN IN"),
            new TestTicketAssignedEvent(TICKET_ID, "ALICE")
        );
    }

    @Test
    void send_rejectedByAggregate_storesNoEvents() {
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        assertThatThrownBy(() -> commandBus.send(new ResolveTestTicketCommand(TICKET_ID, "Too early")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Ticket cannot be resolved in status OPEN");

        assertThat(stream(TICKET_ID)).hasSize(1);
    }

    @Test
    void send_unknownTargetAggregate_throwsAggregateNotFound() {
        assertThatThrownBy(() -> commandBus.send(new AssignTestTicketCommand(TICKET_ID, "alice")))
            .isInstanceOfSatisfying(AggregateNotFoundException.class, exception -> {
                assertThat(exception.aggregateType()).isEqualTo("test-ticket");
                assertThat(exception.aggregateId()).isEqualTo(TICKET_ID.toString());
            });

        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void send_nullTargetAggregateId_failsWithCommandAndAccessor() {
        assertThatThrownBy(() -> commandBus.send(new AssignTestTicketCommand(null, "alice")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("@TargetAggregateId resolved to null")
            .hasMessageContaining(AssignTestTicketCommand.class.getName());
    }

    @Test
    void send_twoChangingCommandsInSameTransaction_secondSeesFirstAndStoresVersionsTwoAndThree() {
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        UUID result = transactionProvider.doInTransaction(() -> {
            commandBus.send(new AssignTestTicketCommand(TICKET_ID, "alice"));
            return commandBus.send(new ResolveTestTicketCommand(TICKET_ID, "Reset mail resent"));
        });

        assertThat(result).isEqualTo(TICKET_ID);
        assertThat(eventStorage.loadSubjectStream(new Subject("test-ticket", TICKET_ID.toString())))
            .extracting(StoredEvent::subjectVersion, stored -> eventSerializer.deserialize(stored.serializedEvent()).payload())
            .containsExactly(
                tuple(Optional.of(1L), new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in")),
                tuple(Optional.of(2L), new TestTicketAssignedEvent(TICKET_ID, "alice")),
                tuple(Optional.of(3L), new TestTicketResolvedEvent(TICKET_ID, "Reset mail resent"))
            );
    }

    @Test
    void send_changingCommandAfterFailedTransactionCreatedAggregate_throwsAggregateNotFound() {
        var failure = new IllegalStateException("Transaction failed after creating the ticket");
        assertThatThrownBy(() -> transactionProvider.doInTransaction(() -> {
            commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));
            throw failure;
        })).isSameAs(failure);

        assertThatThrownBy(() -> commandBus.send(new AssignTestTicketCommand(TICKET_ID, "alice")))
            .isInstanceOf(AggregateNotFoundException.class);

        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void send_changingCommandAfterCreatingCommandInSameTransaction_changesCreatedAggregate() {
        transactionProvider.doInTransaction(() -> {
            commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));
            commandBus.send(new AssignTestTicketCommand(TICKET_ID, "alice"));
        });

        assertThat(stream(TICKET_ID)).containsExactly(
            new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"),
            new TestTicketAssignedEvent(TICKET_ID, "alice")
        );
    }

    @Test
    void loadSubjectStream_afterDeferredAppendInSameTransaction_returnsEachEventOnce() {
        var loaded = new ArrayList<EventMessage<?>>();

        transactionProvider.doInTransaction(() -> {
            commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));
            transactionProvider.defer(() -> loaded.addAll(eventStore.loadSubjectStream(new Subject("test-ticket", TICKET_ID.toString()))));
        });

        assertThat(loaded).<Event>extracting(EventMessage::payload)
            .containsExactly(new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"));
    }

    @Test
    void send_syncPolicyChangingAggregateOnItsCreationEvent_changesCreatedAggregate() {
        var orderCommandBus = commandBus(TestOrder.class);
        policy.setCommandBus(orderCommandBus);

        UUID result = orderCommandBus.send(new PlaceTestOrderCommand(ORDER_ID));

        assertThat(result).isEqualTo(ORDER_ID);
        assertThat(eventStorage.loadSubjectStream(new Subject("test-order", ORDER_ID.toString())))
            .extracting(stored -> eventSerializer.deserialize(stored.serializedEvent()).payload())
            .containsExactly(new TestOrderPlacedEvent(ORDER_ID), new TestOrderConfirmedEvent(ORDER_ID));
    }

    @Test
    void send_aggregateEvent_reachesProcessingGroupsWithCommandAsParent() {
        var command = CommandMessage.from(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"),
            Metadata.at(Instant.parse("2026-10-25T10:00:00Z")));

        commandBus.send(command);

        assertThat(projection.events()).containsExactly(new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"));
        assertThat(projection.metadata()).singleElement()
            .satisfies(metadata -> assertThat(metadata.parentMessageId()).isEqualTo(command.messageId()));
    }

    @Test
    void send_eventWithForeignSubjectId_failsAndStoresNothing() {
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        assertThatThrownBy(() -> commandBus.send(new MisdirectTestTicketCommand(TICKET_ID, OTHER_TICKET_ID)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("a declared @SubjectId must resolve to the aggregate's type and ID")
            .hasMessageContaining(OTHER_TICKET_ID.toString());

        assertThat(eventStorage.events()).hasSize(1);
    }

    @Test
    void send_aggregateEvent_reachesProcessingGroupsWithSubjectVersion() {
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        assertThat(projection.metadata()).singleElement()
            .satisfies(metadata -> assertThat(subjectVersion(metadata)).contains(1L));
    }

    @Test
    void send_aggregateEvent_storesMetadataWithoutSubjectVersion() {
        commandBus.send(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"));

        assertThat(storedMessages(TICKET_ID)).singleElement()
            .satisfies(stored -> assertThat(stored.metadata().property(SUBJECT_VERSION)).isEmpty());
    }

    @Test
    void publish_subjectVersionAsStoredProperty_storesUnversionedEvent() {
        var eventMessage = new EventMessage<>(MessageId.generate(), Optional.of(new Subject("test-ticket", TICKET_ID.toString())),
            new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"), Metadata.at(Instant.now()).withProperty(SUBJECT_VERSION, "1"));

        eventBus().publish(eventMessage);

        assertThat(eventStorage.events()).singleElement()
            .satisfies(stored -> assertThat(stored.eventId()).isEqualTo(eventMessage.messageId()));
        assertThat(stream(TICKET_ID)).isEmpty();
    }

    @Test
    void publish_subjectVersionWithoutSubject_failsWithoutStoring() {
        var eventMessage = EventMessage.from(new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"), Metadata.at(Instant.now())
            .withTransientProperty(SUBJECT_VERSION, "1"));

        assertThatThrownBy(() -> eventBus().publish(eventMessage))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("a subject version requires a subject")
            .hasMessageContaining(eventMessage.messageId().value().toString());

        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void publish_unserializableEventInsideTransaction_failsAtPublish() {
        var eventMessage = EventMessage.from(new UnserializableTestTicketEvent(TICKET_ID), Metadata.at(Instant.now()));
        var reachedAfterPublish = new AtomicBoolean(false);

        assertThatThrownBy(() -> transactionProvider.doInTransaction(() -> {
            eventBus().publish(eventMessage);
            reachedAfterPublish.set(true);
        }))
            .isInstanceOf(EventSerializationException.class)
            .hasMessageContaining(eventMessage.messageId().value().toString())
            .hasRootCauseMessage("Ticket ID cannot be serialized");

        assertThat(reachedAfterPublish).isFalse();
        assertThat(eventStorage.events()).isEmpty();
    }

    @Test
    void update_outsideCommandHandling_appliesEventsToReplayedAggregate() {
        var repository = aggregates().repository(TestTicket.class, TestTicket.State.class);
        var created = repository.<TestTicketOpenedEvent, Event>create(creator -> TestTicket.handle(new OpenTestTicketCommand(TICKET_ID, "Cannot sign in"), creator));

        String assignee = repository.update(created.ticketId(), context -> TestTicket.handle(new AssignTestTicketCommand(TICKET_ID, "alice"), context).state().assignee());

        assertThat(assignee).isEqualTo("alice");
        assertThat(stream(TICKET_ID)).containsExactly(
            new TestTicketOpenedEvent(TICKET_ID, "Cannot sign in"),
            new TestTicketAssignedEvent(TICKET_ID, "alice")
        );
    }

    @Test
    void repository_classWithoutAggregateAnnotation_fails() {
        var aggregates = aggregates();

        assertThatThrownBy(() -> aggregates.repository(UnnamedAggregate.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("annotated with @Aggregate")
            .hasMessageContaining(UnnamedAggregate.class.getName());
    }

    @Test
    void repository_aggregateWithoutAggregateId_fails() {
        var aggregates = aggregates();

        assertThatThrownBy(() -> aggregates.repository(AggregateWithoutAggregateId.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("exactly one accessible @AggregateId record component")
            .hasMessageContaining(AggregateWithoutAggregateId.class.getName());
    }

    @Test
    void repository_aggregateEventHandlerWithUnsupportedParameter_fails() {
        var aggregates = aggregates();

        assertThatThrownBy(() -> aggregates.repository(UnsupportedEventParameter.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unsupported parameter types")
            .hasMessageContaining(UnsupportedEventParameter.class.getName());
    }

    @Test
    void repository_voidEventHandler_fails() {
        var aggregates = aggregates();

        assertThatThrownBy(() -> aggregates.repository(AggregateWithVoidEventHandler.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Invalid handler: return type mismatch.")
            .hasMessageContaining(AggregateWithVoidEventHandler.class.getName());
    }

    @Test
    void repository_overlappingAggregateEventHandlersWithSameOrder_fails() {
        var aggregates = aggregates();

        assertThatThrownBy(() -> aggregates.repository(AggregateWithSameOrderHandlers.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Aggregate event handlers with same order found")
            .hasMessageContaining(AggregateWithSameOrderHandlers.class.getName());
    }

    @Test
    void from_aggregateWithCommandHandlerAnnotation_fails() {
        var repository = aggregates().repository(AggregateWithPlainCommandHandler.class);

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("@AggregateCommandHandler instead of @CommandHandler")
            .hasMessageContaining(AggregateWithPlainCommandHandler.class.getName());
    }

    @Test
    void from_updatingHandlersWithoutCreatingHandler_fails() {
        var repository = aggregates().repository(AggregateWithoutCreatingHandler.class);

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("an @AggregateCommandHandler with AggregateCreator")
            .hasMessageContaining(AggregateWithoutCreatingHandler.class.getName());
    }

    @Test
    void from_commandWithoutTargetAggregateId_fails() {
        var repository = aggregates().repository(AggregateWithUntargetedCommand.class);

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("AggregateContext")
            .hasMessageContaining("the command must declare @TargetAggregateId")
            .hasMessageContaining(ReopenTestTicketCommand.class.getName());
    }

    @Test
    void from_creatingCommandWithTargetAggregateId_fails() {
        var repository = aggregates().repository(AggregateWithTargetedCreation.class);

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("AggregateCreator")
            .hasMessageContaining("a creating command must not declare @TargetAggregateId")
            .hasMessageContaining(ResolveTestTicketCommand.class.getName());
    }

    @Test
    void from_collaboratorTheObjectCreatorCannotProvide_failsWithItsError() {
        var repository = aggregates().repository(CollaboratingTicket.class);
        var objectCreator = new StubObjectCreator(Map.of());

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(TitleFormatter.class.getName());
    }

    @Test
    void from_creatingCommandNotReturningAggregateId_fails() {
        var repository = aggregates().repository(AggregateWithWrongCreationResult.class);

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must return the @AggregateId")
            .hasMessageContaining(AggregateWithWrongCreationResult.class.getName());
    }

    @Test
    void from_updatingHandlerReturningString_fails() {
        var repository = aggregates().repository(AggregateWithWrongUpdateResult.class);

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("expected return type AggregateContext")
            .hasMessageContaining(AggregateWithWrongUpdateResult.class.getName());
    }

    @Test
    void from_instanceUpdatingHandler_fails() {
        var repository = aggregates().repository(AggregateWithInstanceUpdatingHandler.class);

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Expected a static @AggregateCommandHandler")
            .hasMessageContaining(AggregateWithInstanceUpdatingHandler.class.getName());
    }

    @Test
    void from_targetAggregateIdOfOtherTypeThanAggregateId_fails() {
        var repository = aggregates().repository(AggregateWithMistypedTargetAggregateId.class);

        assertThatThrownBy(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("the @TargetAggregateId must have the type of the @AggregateId")
            .hasMessageContaining(AggregateWithMistypedTargetAggregateId.class.getName())
            .hasMessageContaining(String.class.getName());
    }

    @Test
    void and_commandHandlerForAggregateCommand_failsNamingBothHandlers() {
        var aggregateHandlers = AnnotatedAggregateCommandHandler.from(aggregates().repository(TestTicket.class), objectCreator);
        var plainHandlers = AnnotatedCommandHandler.from(new PlainOpenTestTicketHandler());

        assertThatThrownBy(() -> aggregateHandlers.and(plainHandlers))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Ambiguous command handlers found")
            .hasMessageContaining("@AggregateCommandHandler " + TestTicket.class.getName() + "#handle(OpenTestTicketCommand, AggregateCreator)")
            .hasMessageContaining("@CommandHandler " + PlainOpenTestTicketHandler.class.getName() + "#handle(OpenTestTicketCommand)");
    }

    private CommandBus commandBus(Class<?> aggregateClass) {
        var repository = aggregates().repository(aggregateClass);
        return CommandBusSpec.withDefaults()
            .commandHandlers(() -> AnnotatedAggregateCommandHandler.from(repository, objectCreator))
            .create();
    }

    private Aggregates aggregates() {
        return new Aggregates(AggregatesConfigurer.eventSourced(eventStore), eventBus(), new MetadataFactory(new SimplePrincipalProvider(), new SystemTimeProvider()));
    }

    private EventBus eventBus() {
        return EventBusSpec.withDefaults()
            .processingGroups(() -> {
                var projectionGroup = AnnotatedEventHandler.from(projection);
                var policyGroup = AnnotatedEventHandler.from(policy);
                return projectionGroup.and(policyGroup);
            })
            .sinks(eventStore.inlet())
            .create();
    }

    private List<Event> stream(UUID ticketId) {
        return storedMessages(ticketId).stream()
            .map(EventMessage::payload)
            .toList();
    }

    private List<EventMessage<Event>> storedMessages(UUID ticketId) {
        return eventStorage.loadSubjectStream(new Subject("test-ticket", ticketId.toString())).stream()
            .map(stored -> eventSerializer.<Event>deserialize(stored.serializedEvent()))
            .toList();
    }

    record RejectTicketCommand(UUID ticketId, IllegalStateException failure) implements Command<UUID> {
    }

    @Aggregate("test-ticket")
    static class RejectedTicket {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(RejectTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            creator.create(new TestTicketOpenedEvent(command.ticketId(), "Title"));
            throw command.failure();
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    record ReturnPrevious(@TargetAggregateId UUID ticketId, AggregateContext<OtherContext.State, Event> previous) implements Command<UUID> {
    }

    @Aggregate("test-ticket")
    static class OtherContext {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
        }

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(ReturnPrevious command, AggregateContext<State, Event> ticket) {
            ticket.apply(new TestTicketAssignedEvent(command.ticketId(), "alice"));
            return command.previous();
        }

        @AggregateState
        record State(@AggregateId UUID id) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }

            @AggregateEventHandler
            State on(TestTicketAssignedEvent event) {
                return this;
            }
        }
    }

    record DescribeById(@TargetAggregateId UUID ticketId) implements Command<String> {
    }

    @Aggregate("test-ticket")
    static class WrongCreationEvent {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketAssignedEvent, Event> creator) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID id) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }

            @AggregateEventHandler
            State on(TestTicketAssignedEvent event) {
                return this;
            }
        }
    }

    @Aggregate("test-ticket")
    static class WrongChangeEvent {

        @AggregateCommandHandler
        public static AggregateContext<State, TestTicketOpenedEvent> handle(AssignTestTicketCommand command, AggregateContext<State, TestTicketOpenedEvent> ticket) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID id) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("test-ticket")
    static class MismatchedReturn {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(AssignTestTicketCommand command, AggregateContext<State, TestTicketAssignedEvent> ticket) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID id) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("test-ticket")
    static class WrongUpdateId {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(DescribeById command, AggregateContext<State, Event> ticket) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID id) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("wrong-context")
    static class WrongContext {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<TestTicket.State, TestTicketOpenedEvent, Event> creator) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    sealed interface Lifecycle extends Event permits Closed {
    }

    record Opened(UUID id) implements Event {
    }

    record Closed() implements Lifecycle {
    }

    @Aggregate("missing-transition")
    static class MissingTransition {

        @AggregateCommandHandler
        public static AggregateContext<State, Lifecycle> handle(OpenTestTicketCommand command, AggregateCreator<State, Opened, Lifecycle> creator) {
            return creator.create(new Opened(command.ticketId()));
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(Opened event) {
                return new State(event.id());
            }
        }
    }

    @Aggregate("test-ticket")
    public static class ObservedTicket {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
        }

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(AssignTestTicketCommand command, AggregateContext<State, Event> ticket) {
            return ticket.apply(new TestTicketAssignedEvent(command.ticketId(), command.assignee()));
        }

        @AggregateState
        record State(@AggregateId UUID ticketId, String lastApplied) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId(), "");
            }

            @AggregateEventHandler
            State on(TestTicketAssignedEvent event, MessageId messageId, Instant timestamp) {
                return new State(ticketId, messageId + "@" + timestamp);
            }
        }
    }

    @ProcessingGroup("test-order-confirmation")
    public static class ConfirmPlacedOrderPolicy {

        private CommandBus commandBus;

        public void setCommandBus(CommandBus commandBus) {
            this.commandBus = commandBus;
        }

        @EventHandler
        public void on(TestOrderPlacedEvent event) {
            commandBus.send(new ConfirmTestOrderCommand(event.orderId()));
        }
    }

    @Aggregate("test-order")
    public static class TestOrder {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(PlaceTestOrderCommand command, AggregateCreator<State, TestOrderPlacedEvent, Event> creator) {
            return creator.create(new TestOrderPlacedEvent(command.orderId()));
        }

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(PlaceConfirmedOrderCommand command, AggregateCreator<State, TestOrderPlacedEvent, Event> creator) {
            var order = creator.create(new TestOrderPlacedEvent(command.orderId()));
            return order.apply(new TestOrderConfirmedEvent(order.state().orderId()));
        }

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(ConfirmTestOrderCommand command, AggregateContext<State, Event> order) {
            return order.apply(new TestOrderConfirmedEvent(order.state().orderId()));
        }

        @AggregateState
        record State(@AggregateId UUID orderId) {

            @AggregateEventHandler
            static State on(TestOrderPlacedEvent event) {
                return new State(event.orderId());
            }

            @AggregateEventHandler
            State on(TestOrderConfirmedEvent event) {
                return this;
            }
        }
    }

    public record PlaceConfirmedOrderCommand(UUID orderId) implements Command<UUID> {
    }

    public record PlaceTestOrderCommand(UUID orderId) implements Command<UUID> {
    }

    public record ConfirmTestOrderCommand(@TargetAggregateId UUID orderId) implements Command<UUID> {
    }

    public record TestOrderPlacedEvent(UUID orderId) implements Event {
    }

    public record TestOrderConfirmedEvent(UUID orderId) implements Event {
    }

    public static class PlainOpenTestTicketHandler {

        @CommandHandler
        public UUID handle(OpenTestTicketCommand command) {
            return command.ticketId();
        }
    }

    public interface TitleFormatter {

        String format(String value);
    }

    private static class UpperCaseTitleFormatter implements TitleFormatter {

        @Override
        public String format(String value) {
            return value.toUpperCase();
        }
    }

    private record StubObjectCreator(Map<Class<?>, Object> objects) implements ObjectCreator {

        @Override
        public <T> Provider<T> create(Class<T> clazz) {
            var object = objects.get(clazz);
            if (object == null) {
                throw new IllegalArgumentException("No object for " + clazz.getName());
            }
            return new SingletonProvider<>(clazz.cast(object));
        }
    }

    @Aggregate("test-ticket")
    public static class CollaboratingTicket {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, TitleFormatter formatter, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), formatter.format(command.title())));
        }

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(AssignTestTicketCommand command, TitleFormatter formatter, AggregateContext<State, Event> ticket) {
            return ticket.apply(new TestTicketAssignedEvent(command.ticketId(), formatter.format(command.assignee())));
        }

        @AggregateState
        record State(@AggregateId UUID ticketId, String assignee) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId(), "");
            }

            @AggregateEventHandler
            State on(TestTicketAssignedEvent event) {
                return new State(ticketId, event.assignee());
            }
        }
    }

    @Aggregate("test-ticket")
    public static class OrderedTicket {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
        }

        @AggregateState
        record State(@AggregateId UUID ticketId, String applied) {

            @AggregateEventHandler(order = 2)
            State on(Event event) {
                return new State(ticketId, applied + ", any");
            }

            @AggregateEventHandler(order = 1)
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId(), "opened");
            }
        }
    }

    @Aggregate("same-order-handlers")
    public static class AggregateWithSameOrderHandlers {

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            State on(Event event) {
                return this;
            }

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    public static class UnnamedAggregate {

    }

    @Aggregate("without-aggregate-id")
    public static class AggregateWithoutAggregateId {

        @AggregateState
        record State(UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("unsupported-event-parameter")
    public static class UnsupportedEventParameter {

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event, Integer count) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("void-event-handler")
    public static class AggregateWithVoidEventHandler {

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static void on(TestTicketOpenedEvent event) {
            }
        }
    }

    @Aggregate("wrong-update-result")
    public static class AggregateWithWrongUpdateResult {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
        }

        @AggregateCommandHandler
        public static String handle(ResolveTestTicketCommand command, AggregateContext<State, Event> ticket) {
            return command.resolution();
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("plain-command-handler")
    public static class AggregateWithPlainCommandHandler {

        @CommandHandler
        public static UUID handle(ResolveTestTicketCommand command) {
            return command.ticketId();
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("without-creation-handler")
    public static class AggregateWithoutCreatingHandler {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(ResolveTestTicketCommand command, AggregateContext<State, Event> ticket) {
            return ticket;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("untargeted")
    public static class AggregateWithUntargetedCommand {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
        }

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(ReopenTestTicketCommand command, AggregateContext<State, Event> ticket) {
            return ticket;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("test-ticket")
    static class MissingContext {

        @AggregateCommandHandler
        public static void handle(ResolveTestTicketCommand command) {
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("test-ticket")
    static class BothContexts {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator, AggregateContext<State, Event> ticket) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("test-ticket")
    static class DuplicateCreator {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command,
                                                            AggregateCreator<State, TestTicketOpenedEvent, Event> first,
                                                            AggregateCreator<State, TestTicketOpenedEvent, Event> second) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("test-ticket")
    static class ReturningCreator {

        @AggregateCommandHandler
        public static UUID handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return command.ticketId();
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("targeted-creation")
    public static class AggregateWithTargetedCreation {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(ResolveTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("wrong-creation-result")
    public static class AggregateWithWrongCreationResult {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(DescribeTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    public record DescribeTestTicketCommand(String title) implements Command<String> {
    }

    @Aggregate("eventless")
    public static class EventlessAggregate {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return null;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("unassigned-id")
    public static class AggregateNotAssigningId {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(null);
            }
        }
    }

    public record ReopenTestTicketCommand(UUID ticketId) implements Command<UUID> {
    }

    @Aggregate("instance-updating-handler")
    public static class AggregateWithInstanceUpdatingHandler {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
        }

        @AggregateCommandHandler
        public AggregateContext<State, Event> handle(AssignTestTicketCommand command, AggregateContext<State, Event> ticket) {
            return ticket;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    @Aggregate("mistyped-target-aggregate-id")
    public static class AggregateWithMistypedTargetAggregateId {

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
            return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
        }

        @AggregateCommandHandler
        public static AggregateContext<State, Event> handle(ReopenTestTicketByNameCommand command, AggregateContext<State, Event> ticket) {
            return ticket;
        }

        @AggregateState
        record State(@AggregateId UUID ticketId) {

            @AggregateEventHandler
            static State on(TestTicketOpenedEvent event) {
                return new State(event.ticketId());
            }
        }
    }

    public record ReopenTestTicketByNameCommand(@TargetAggregateId String ticketId) implements Command<UUID> {
    }

    public record UnserializableTestTicketEvent(UUID ticketId) implements Event {

        @Override
        public UUID ticketId() {
            throw new IllegalStateException("Ticket ID cannot be serialized");
        }
    }
}
