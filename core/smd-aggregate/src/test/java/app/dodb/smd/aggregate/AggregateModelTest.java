package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.metadata.Metadata;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AggregateModelTest {

    @Test
    void inspect_classWithoutAggregateAnnotation_fails() {
        assertThatThrownBy(() -> AggregateModel.inspect(UnnamedAggregate.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("annotated with @Aggregate")
            .hasMessageContaining(UnnamedAggregate.class.getName());
    }

    @Test
    void inspect_aggregateWithoutAggregateId_fails() {
        assertThatThrownBy(() -> AggregateModel.inspect(AggregateWithoutAggregateId.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("exactly one accessible @AggregateId record component")
            .hasMessageContaining(AggregateWithoutAggregateId.class.getName());
    }

    @Test
    void inspect_aggregateEventHandlerWithUnsupportedParameter_fails() {
        assertThatThrownBy(() -> AggregateModel.inspect(UnsupportedEventParameter.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unsupported parameter types")
            .hasMessageContaining(UnsupportedEventParameter.class.getName());
    }

    @Test
    void inspect_voidEventHandler_fails() {
        assertThatThrownBy(() -> AggregateModel.inspect(AggregateWithVoidEventHandler.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Invalid handler: return type mismatch.")
            .hasMessageContaining(AggregateWithVoidEventHandler.class.getName());
    }

    @Test
    void inspect_overlappingAggregateEventHandlersWithSameOrder_fails() {
        assertThatThrownBy(() -> AggregateModel.inspect(AggregateWithSameOrderHandlers.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Aggregate event handlers with same order found")
            .hasMessageContaining(AggregateWithSameOrderHandlers.class.getName());
    }

    @Test
    void inspect_missingState_reportsAggregate() {
        assertThatThrownBy(() -> AggregateModel.inspect(MissingState.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("exactly one nested @AggregateState record")
            .hasMessageContaining(MissingState.class.getName());
    }

    @Test
    void inspect_multipleStates_reportsAggregate() {
        assertThatThrownBy(() -> AggregateModel.inspect(MultipleStates.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("exactly one nested @AggregateState record")
            .hasMessageContaining(MultipleStates.class.getName());
    }

    @Test
    void inspect_nonRecordState_reportsAggregate() {
        assertThatThrownBy(() -> AggregateModel.inspect(MutableState.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("exactly one nested @AggregateState record")
            .hasMessageContaining(MutableState.class.getName());
    }

    @Test
    void inspect_noStaticTransition_reportsState() {
        assertThatThrownBy(() -> AggregateModel.inspect(NoCreation.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("static @AggregateEventHandler")
            .hasMessageContaining(NoCreation.State.class.getName());
    }

    @Test
    void replay_eventMatchingUnrelatedInterfacesAtSameOrder_appliesBothHandlers() {
        var model = AggregateModel.inspect(Counter.class);
        List<EventMessage<?>> history = List.of(message(new Started("first")), message(new SharedChange()));

        var state = model.replay(null, history);

        assertThat(state).isEqualTo(new Counter.State("first", 3));
    }

    @Test
    void replay_unhandledEvent_keepsStateAndContinuesReplay() {
        var model = AggregateModel.inspect(Counter.class);
        List<EventMessage<?>> history = List.of(
            message(new Started("first")),
            message(new Incremented()),
            message(new NotificationSent()),
            message(new Incremented())
        );

        var state = model.replay(null, history);

        assertThat(state).isEqualTo(new Counter.State("first", 2));
    }

    @Test
    void create_unhandledEvent_reportsStateAndEvent() {
        var model = AggregateModel.inspect(Counter.class);

        assertThatThrownBy(() -> model.create(message(new NotificationSent())))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("expected a static @AggregateEventHandler")
            .hasMessageContaining(Counter.State.class.getName())
            .hasMessageContaining(NotificationSent.class.getName());
    }

    @Test
    void create_nullId_reportsAccessor() {
        var model = AggregateModel.inspect(Counter.class);

        assertThatThrownBy(() -> model.create(message(new Started(null))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("Invalid aggregate state: @AggregateId must not be null.")
            .hasMessageContaining(Counter.State.class.getName() + "#id()");
    }

    @Test
    void replay_changedIdentity_reportsBothIdsAndTransition() {
        var model = AggregateModel.inspect(Counter.class);
        List<EventMessage<?>> history = List.of(message(new Started("first")), message(new Renamed("second")));

        assertThatThrownBy(() -> model.replay(null, history))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("Invalid aggregate event handler: the method must preserve @AggregateId.")
            .hasMessageContaining(Counter.State.class.getName() + "#on(Renamed)")
            .hasMessageContaining("Expected:\n    first")
            .hasMessageContaining("Found:\n    second");
    }

    @Test
    void replay_nullTransition_reportsHandler() {
        var model = AggregateModel.inspect(Counter.class);
        List<EventMessage<?>> history = List.of(message(new Started("first")), message(new Invalidated()));

        assertThatThrownBy(() -> model.replay(null, history))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("non-null state")
            .hasMessageContaining(Counter.State.class.getName());
    }

    @Test
    void replay_transitionThrows_preservesException() {
        var model = AggregateModel.inspect(Counter.class);
        var failure = new IllegalStateException("Rejected transition");
        List<EventMessage<?>> history = List.of(message(new Started("first")), message(new Rejected(failure)));

        assertThatThrownBy(() -> model.replay(null, history))
            .isSameAs(failure);
    }

    @Test
    void create_multipleMatchingHandlers_passesCreatedStateToNextHandlerInOrder() {
        var model = AggregateModel.inspect(OrderedCounter.class);

        var state = model.create(message(new Started("first")));

        assertThat(state).isEqualTo(new OrderedCounter.State("first", Instant.EPOCH));
    }

    @Test
    void create_instanceHandlerWithLowerOrder_runsAfterCreator() {
        var model = AggregateModel.inspect(LateCreator.class);

        var state = model.create(message(new Started("first")));

        assertThat(state).isEqualTo(new LateCreator.State("first", true));
    }

    @Test
    void inspect_secondStaticHandler_rejectsDuringDiscovery() {
        assertThatThrownBy(() -> AggregateModel.inspect(TwoCreators.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("multiple static @AggregateEventHandler methods")
            .hasMessageContaining(Started.class.getName())
            .hasMessageContaining(TwoCreators.State.class.getName() + "#on(Event)");
    }

    @Test
    void create_creationEvent_returnsInitialState() {
        var model = AggregateModel.inspect(Counter.class);

        var state = model.create(message(new Started("first")));

        assertThat(state).isEqualTo(new Counter.State("first", 0));
    }

    @Test
    void replay_handlerMatchingCreationAndUpdates_appliesLaterEventToCreatedState() {
        var model = AggregateModel.inspect(OrderedCounter.class);
        var later = Instant.EPOCH.plusSeconds(1);
        List<EventMessage<?>> history = List.of(message(new Started("first")), EventMessage.from(new Incremented(), Metadata.at(later)));

        var state = model.replay(null, history);

        assertThat(state).isEqualTo(new OrderedCounter.State("first", later));
    }

    @Test
    void replay_repeatedCreation_rejectsSecondCreation() {
        var model = AggregateModel.inspect(OrderedCounter.class);
        List<EventMessage<?>> history = List.of(message(new Started("first")), message(new Started("first")));

        assertThatThrownBy(() -> model.replay(null, history))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("a creation event cannot be applied to existing state")
            .hasMessageContaining(OrderedCounter.State.class.getName() + "#on(Started)");
    }

    @Test
    void replay_updateBeforeCreation_rejectsUpdate() {
        var model = AggregateModel.inspect(Counter.class);

        assertThatThrownBy(() -> model.replay(null, List.of(message(new Incremented()))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("expected a static @AggregateEventHandler")
            .hasMessageContaining(Counter.State.class.getName())
            .hasMessageContaining(Incremented.class.getName());
    }

    @Test
    void replay_historyWithCreationAndUpdates_returnsLatestState() {
        var model = AggregateModel.inspect(Counter.class);
        List<EventMessage<?>> history = List.of(message(new Started("first")), message(new Incremented()), message(new Incremented()));

        var state = model.replay(null, history);

        assertThat(state).isEqualTo(new Counter.State("first", 2));
    }

    @Test
    void replay_updatesWithInitialState_continuesFromThatState() {
        assertReplayFromInitialState(AggregateModel.inspect(Counter.class));
    }

    private <S extends Record> void assertReplayFromInitialState(AggregateModel<S> model) {
        var initial = model.replay(null, List.of(message(new Started("first")), message(new Incremented())));

        var state = model.replay(initial, List.of(message(new Incremented())));

        assertThat(initial).isEqualTo(new Counter.State("first", 1));
        assertThat(state).isEqualTo(new Counter.State("first", 2));
    }

    private EventMessage<Event> message(Event event) {
        return EventMessage.from(event, Metadata.at(Instant.EPOCH));
    }

    @Aggregate("missing")
    static class MissingState {
    }

    @Aggregate("multiple")
    static class MultipleStates {

        @AggregateState
        record First() {
        }

        @AggregateState
        record Second() {
        }
    }

    @Aggregate("mutable")
    static class MutableState {

        @AggregateState
        static class State {
        }
    }

    @Aggregate("no-creation")
    static class NoCreation {

        @AggregateState
        record State(@AggregateId String id) {
        }
    }

    @Aggregate("counter")
    static class Counter {

        @AggregateState
        record State(@AggregateId String id, int value) {

            @AggregateEventHandler
            static State on(Started event) {
                return new State(event.id(), 0);
            }

            @AggregateEventHandler
            State on(Incremented event) {
                return new State(id, value + 1);
            }

            @AggregateEventHandler
            State on(Change event) {
                return new State(id, value + 1);
            }

            @AggregateEventHandler
            State on(Audited event) {
                return new State(id, value + 2);
            }

            @AggregateEventHandler
            State on(Renamed event) {
                return new State(event.id(), value);
            }

            @AggregateEventHandler
            State on(Invalidated event) {
                return null;
            }

            @AggregateEventHandler
            State on(Rejected event) {
                throw event.failure();
            }
        }
    }

    interface Change extends Event {
    }

    interface Audited extends Event {
    }

    record SharedChange() implements Change, Audited {
    }

    record Started(String id) implements Event {
    }

    record NotificationSent() implements Event {
    }

    record Incremented() implements Event {
    }

    record Renamed(String id) implements Event {
    }

    record Invalidated() implements Event {
    }

    record Rejected(IllegalStateException failure) implements Event {
    }

    @Aggregate("ordered-counter")
    static class OrderedCounter {

        @AggregateState
        record State(@AggregateId String id, Instant timestamp) {

            @AggregateEventHandler
            State on(Event event, Instant timestamp) {
                return new State(id, timestamp);
            }

            @AggregateEventHandler
            static State on(Started event) {
                return new State(event.id(), Instant.MIN);
            }
        }
    }

    @Aggregate("late-creator")
    static class LateCreator {

        @AggregateState
        record State(@AggregateId String id, boolean updated) {

            @AggregateEventHandler(order = 1)
            State on(Event event) {
                return new State(id, true);
            }

            @AggregateEventHandler(order = 2)
            static State on(Started event) {
                return new State(event.id(), false);
            }
        }
    }

    @Aggregate("two-creators")
    static class TwoCreators {

        @AggregateState
        record State(@AggregateId String id) {

            @AggregateEventHandler(order = 1)
            static State on(Started event) {
                throw new AssertionError("Creation should not run");
            }

            @AggregateEventHandler(order = 2)
            static State on(Event event) {
                throw new AssertionError("Second creation should not run");
            }
        }
    }

    @Aggregate("same-order-handlers")
    public static class AggregateWithSameOrderHandlers {

        @AggregateState
        record State(@AggregateId String id) {

            @AggregateEventHandler
            State on(Event event) {
                return this;
            }

            @AggregateEventHandler
            State on(Incremented event) {
                return this;
            }

            @AggregateEventHandler
            static State on(Started event) {
                return new State(event.id());
            }
        }
    }

    public static class UnnamedAggregate {

    }

    @Aggregate("without-aggregate-id")
    public static class AggregateWithoutAggregateId {

        @AggregateState
        record State(String id) {

            @AggregateEventHandler
            static State on(Started event) {
                return new State(event.id());
            }
        }
    }

    @Aggregate("unsupported-event-parameter")
    public static class UnsupportedEventParameter {

        @AggregateState
        record State(@AggregateId String id) {

            @AggregateEventHandler
            static State on(Started event, Integer count) {
                return new State(event.id());
            }
        }
    }

    @Aggregate("void-event-handler")
    public static class AggregateWithVoidEventHandler {

        @AggregateState
        record State(@AggregateId String id) {

            @AggregateEventHandler
            static void on(Started event) {
            }
        }
    }
}
