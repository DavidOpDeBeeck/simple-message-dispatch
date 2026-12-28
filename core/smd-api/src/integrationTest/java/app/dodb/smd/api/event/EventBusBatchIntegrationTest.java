package app.dodb.smd.api.event;

import app.dodb.smd.api.event.bus.EventBusSpec;
import app.dodb.smd.api.event.delivery.EventSubscriber;
import app.dodb.smd.api.event.delivery.SynchronousEventDispatcher;
import app.dodb.smd.api.metadata.Metadata;
import app.dodb.smd.api.metadata.principal.SimplePrincipal;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventBusBatchIntegrationTest {

    private final Metadata eventMetadata = Metadata.at(Instant.EPOCH).withPrincipal(SimplePrincipal.create());
    private final SynchronousEventDispatcher dispatcher = new SynchronousEventDispatcher();
    private final List<EventMessage<?>> received = new CopyOnWriteArrayList<>();
    private final Listener observer = new Listener("observer", received::add);
    private final EventMessage<Changed> first = message("first");
    private final EventMessage<Changed> second = message("second");
    private final EventMessage<Changed> nested = message("nested");

    @Test
    void publishAll_nestedPublications_interceptsAndDeliversEventsInPublicationOrder() {
        // Given
        var interceptor = new EventBusInterceptorForTest();
        var eventBus = EventBusSpec.withDefaults()
            .interceptors(interceptor)
            .sinks(dispatcher.inlet())
            .create();
        var third = message("third");
        var fourth = message("fourth");
        var publisher = onFirst(() -> {
            eventBus.publish(nested);
            eventBus.publishAll(List.of(third, fourth));
        });

        // When
        try (var _ = dispatcher.subscribe(publisher);
             var _ = dispatcher.subscribe(observer)) {
            eventBus.publishAll(List.of(first, second));
        }

        // Then
        assertThat(received).containsExactly(first, second, nested, third, fourth);
        assertThat(interceptor.getInterceptedEvents()).containsExactly(
            first.payload(), second.payload(), nested.payload(), third.payload(), fourth.payload()
        );
    }

    @Test
    void publishAll_nestedEvent_inheritsMetadataFromPublishingEvent() {
        // Given
        var eventBus = EventBusSpec.withDefaults().sinks(dispatcher.inlet()).create();
        var publisher = onFirst(() -> eventBus.publish(new Changed("child"), metadata -> metadata.withProperty("source", "listener")));

        // When
        try (var _ = dispatcher.subscribe(publisher);
             var _ = dispatcher.subscribe(observer)) {
            eventBus.publishAll(List.of(first, second));
        }

        // Then
        assertThat(received).hasSize(3);
        var child = received.getLast();
        assertThat(child.payload()).isEqualTo(new Changed("child"));
        assertThat(child.metadata().parentMessageId()).isEqualTo(first.messageId());
        assertThat(child.metadata().principal()).isEqualTo(first.metadata().principal());
        assertThat(child.metadata().property("ticket")).contains("first");
        assertThat(child.metadata().property("source")).contains("listener");
    }

    @Test
    void publishAll_queuedEventFails_propagatesFailureAndDiscardsRemainingEvents() {
        // Given
        var eventBus = EventBusSpec.withDefaults().sinks(dispatcher.inlet()).create();
        var failure = new IllegalStateException("Listener failed");
        var publisher = onFirst(() -> eventBus.publishAll(List.of(nested, message("discarded"))));
        var failing = new Listener("failing", event -> {
            if (event.equals(nested)) {
                throw failure;
            }
        });

        // When / Then
        try (var _ = dispatcher.subscribe(publisher);
             var _ = dispatcher.subscribe(observer);
             var _ = dispatcher.subscribe(failing)) {
            assertThatThrownBy(() -> eventBus.publishAll(List.of(first))).isSameAs(failure);
        }

        assertThat(received).containsExactly(first, nested);
    }

    @Test
    void publish_afterFailedBatch_dispatchesImmediately() {
        // Given
        var eventBus = EventBusSpec.withDefaults().sinks(dispatcher.inlet()).create();
        var failing = onFirst(() -> {
            throw new IllegalStateException("Listener failed");
        });

        try (var _ = dispatcher.subscribe(failing);
             var _ = dispatcher.subscribe(observer)) {
            assertThatThrownBy(() -> eventBus.publishAll(List.of(first, second))).isInstanceOf(IllegalStateException.class);

            // When
            eventBus.publish(nested);
        }

        // Then
        assertThat(received).containsExactly(nested);
    }

    @Test
    void publishAll_publicationOnAnotherThread_dispatchesIndependently() {
        // Given
        var eventBus = EventBusSpec.withDefaults().sinks(dispatcher.inlet()).create();
        var publisher = onFirst(() -> {
            var published = CompletableFuture.runAsync(() -> eventBus.publish(nested));
            assertThat(published).succeedsWithin(5, SECONDS);
        });

        // When
        try (var _ = dispatcher.subscribe(publisher);
             var _ = dispatcher.subscribe(observer)) {
            eventBus.publishAll(List.of(first));
        }

        // Then
        assertThat(received).containsExactly(nested, first);
    }

    @Test
    void publishAll_publicationOnAnotherBus_dispatchesImmediately() {
        // Given
        var eventBus = EventBusSpec.withDefaults().sinks(dispatcher.inlet()).create();
        var other = EventBusSpec.withDefaults().sinks(dispatcher.inlet()).create();
        var publisher = onFirst(() -> other.publish(nested));

        // When
        try (var _ = dispatcher.subscribe(publisher);
             var _ = dispatcher.subscribe(observer)) {
            eventBus.publishAll(List.of(first));
        }

        // Then
        assertThat(received).containsExactly(nested, first);
    }

    @Test
    void publish_outsideBatch_dispatchesNestedEventImmediately() {
        // Given
        var eventBus = EventBusSpec.withDefaults().sinks(dispatcher.inlet()).create();
        var publisher = onFirst(() -> eventBus.publish(nested));

        // When
        try (var _ = dispatcher.subscribe(publisher);
             var _ = dispatcher.subscribe(observer)) {
            eventBus.publish(first);
        }

        // Then
        assertThat(received).containsExactly(nested, first);
    }

    private Listener onFirst(Runnable action) {
        return new Listener("publisher", event -> {
            if (event.equals(first)) {
                action.run();
            }
        });
    }

    private EventMessage<Changed> message(String ticket) {
        return EventMessage.from(new Changed(ticket), eventMetadata.withProperty("ticket", ticket));
    }

    private record Changed(String ticket) implements Event {
    }

    private record Listener(String name, Consumer<EventMessage<?>> handler) implements EventSubscriber {

        @Override
        public <E extends Event> void on(EventMessage<E> event) {
            handler.accept(event);
        }
    }
}
