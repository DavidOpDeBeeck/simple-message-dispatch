package app.dodb.smd.aggregate;

import java.util.List;

import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static java.util.Comparator.comparingInt;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Stream.concat;

record AggregateEventHandlerRegistry<S extends Record>(Class<S> stateType,
                                                       List<AnnotatedAggregateEventHandler<S, ?>> creationHandlers,
                                                       List<AnnotatedAggregateEventHandler<S, ?>> updateHandlers) {

    AggregateEventHandlerRegistry(Class<S> stateType,
                                  List<AnnotatedAggregateEventHandler<S, ?>> creationHandlers,
                                  List<AnnotatedAggregateEventHandler<S, ?>> updateHandlers) {
        this.stateType = requireNonNull(stateType);
        this.creationHandlers = List.copyOf(creationHandlers);
        this.updateHandlers = requireNonNull(updateHandlers).stream()
            .sorted(comparingInt(AnnotatedAggregateEventHandler::order))
            .toList();

        if (creationHandlers.isEmpty()) {
            throw new IllegalArgumentException("""
                Invalid aggregate state: a static @AggregateEventHandler must create the initial state.

                    State:
                    %s
                """.formatted(logClass(stateType)));
        }

        concat(this.creationHandlers.stream(), this.updateHandlers.stream())
            .map(AnnotatedAggregateEventHandler::eventType)
            .distinct()
            .forEach(this::validateHandlers);
    }

    List<AnnotatedAggregateEventHandler<S, ?>> creationHandlersFor(Class<?> eventType) {
        var handlers = handlersFor(eventType);
        if (handlers.isEmpty() || !handlers.getFirst().createsState()) {
            throw new IllegalArgumentException("""
                Invalid aggregate creation: expected a static @AggregateEventHandler.

                    State:
                    %s

                    Event:
                    %s
                """.formatted(logClass(stateType), logClass(eventType)));
        }
        return handlers;
    }

    List<AnnotatedAggregateEventHandler<S, ?>> updateHandlersFor(Class<?> eventType) {
        var handlers = handlersFor(eventType);
        if (!handlers.isEmpty() && handlers.getFirst().createsState()) {
            throw new IllegalArgumentException("""
                Invalid aggregate update: a creation event cannot be applied to existing state.

                    Event:
                    %s

                    Handler:
                    %s
                """.formatted(logClass(eventType), handlers.getFirst()));
        }
        return handlers;
    }

    private List<AnnotatedAggregateEventHandler<S, ?>> handlersFor(Class<?> eventType) {
        return concat(creationHandlers.stream(), updateHandlers.stream())
            .filter(handler -> handler.handles(eventType))
            .toList();
    }

    private void validateHandlers(Class<?> eventType) {
        var matches = handlersFor(eventType);
        for (int i = 1; i < matches.size(); i++) {
            var previous = matches.get(i - 1);
            var current = matches.get(i);
            if (current.createsState()) {
                throw new IllegalArgumentException("""
                    Invalid aggregate creation: multiple static @AggregateEventHandler methods match the same event.

                        Event:
                        %s

                        Handlers:
                        %s
                        %s
                    """.formatted(logClass(eventType), previous, current));
            }
            if (!previous.createsState() && previous.order() == current.order()) {
                throw new IllegalArgumentException("""
                    Aggregate event handlers with same order found. Assign distinct orders to matching instance handlers.

                        Event:
                        %s

                        Order:
                        %d

                        Handlers:
                        %s
                        %s
                    """.formatted(logClass(eventType), current.order(), previous, current));
            }
        }
    }
}
