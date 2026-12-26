package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.metadata.Metadata;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AggregateModelTest {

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
    void apply_changedIdentity_reportsBothIdsAndTransition() {
        var model = AggregateModel.inspect(Counter.class, Counter.State.class);
        var state = new Counter.State("first", 1);

        assertThatThrownBy(() -> model.apply(state, message(new Renamed("second"))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Cannot change @AggregateId")
            .hasMessageContaining("first")
            .hasMessageContaining("second")
            .hasMessageContaining(Counter.State.class.getName());
    }

    @Test
    void apply_nullTransition_reportsHandler() {
        var model = AggregateModel.inspect(Counter.class, Counter.State.class);
        var state = new Counter.State("first", 1);

        assertThatThrownBy(() -> model.apply(state, message(new Invalidated())))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("non-null state")
            .hasMessageContaining(Counter.State.class.getName());
    }

    @Test
    void apply_transitionThrows_preservesException() {
        var model = AggregateModel.inspect(Counter.class, Counter.State.class);
        var failure = new IllegalStateException("Rejected transition");

        assertThatThrownBy(() -> model.apply(new Counter.State("first", 1), message(new Rejected(failure))))
            .isSameAs(failure);
    }

    @Test
    void apply_multipleEvents_preservesEarlierState() {
        var model = AggregateModel.inspect(Counter.class, Counter.State.class);
        var initial = model.apply(null, message(new Started("first")));

        var updated = model.apply(initial, message(new Incremented()));

        assertThat(initial).isEqualTo(new Counter.State("first", 0));
        assertThat(updated).isEqualTo(new Counter.State("first", 1));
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

    record Started(String id) implements Event {
    }

    record Incremented() implements Event {
    }

    record Renamed(String id) implements Event {
    }

    record Invalidated() implements Event {
    }

    record Rejected(IllegalStateException failure) implements Event {
    }
}
