package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.message.MessageId;
import app.dodb.smd.api.metadata.Metadata;
import app.dodb.smd.api.metadata.principal.Principal;
import app.dodb.smd.api.utils.MessageArgumentBinder;
import app.dodb.smd.api.utils.handlerstrategy.AllowedParameterTypesStrategy;
import app.dodb.smd.api.utils.handlerstrategy.AtLeastOneParameterStrategy;
import app.dodb.smd.api.utils.handlerstrategy.AtMostOneAssignableParameterStrategy;
import app.dodb.smd.api.utils.handlerstrategy.ExactlyOneAssignableParameterStrategy;
import app.dodb.smd.api.utils.handlerstrategy.HandlerValidationStrategy;
import app.dodb.smd.api.utils.handlerstrategy.MetadataValueParameterStrategy;
import app.dodb.smd.api.utils.handlerstrategy.ReturnTypeStrategy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static app.dodb.smd.api.utils.ExceptionUtils.rethrow;
import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static app.dodb.smd.api.utils.LoggingUtils.logMethod;
import static app.dodb.smd.api.utils.LoggingUtils.logMethods;
import static app.dodb.smd.api.utils.MessageArgumentBinder.fromMethodParameters;
import static app.dodb.smd.api.utils.handlerstrategy.HandlerValidationStrategy.validateHandler;
import static java.util.Arrays.stream;
import static java.util.Comparator.comparingInt;
import static java.util.Objects.requireNonNull;

record AggregateModel<S extends Record>(Class<?> aggregateClass, String aggregateType, Class<S> stateType, Method idAccessor,
                                         List<AggregateEventHandlerMethod> aggregateEventHandlers) {

    private static final List<HandlerValidationStrategy> EVENT_HANDLER_STRATEGIES = List.of(
        new AtLeastOneParameterStrategy(),
        new ExactlyOneAssignableParameterStrategy(Event.class),
        new AtMostOneAssignableParameterStrategy(MessageId.class),
        new AtMostOneAssignableParameterStrategy(Metadata.class),
        new AtMostOneAssignableParameterStrategy(Principal.class),
        new AtMostOneAssignableParameterStrategy(Instant.class),
        new MetadataValueParameterStrategy(),
        new AllowedParameterTypesStrategy(Set.of(Event.class, MessageId.class, Metadata.class, Principal.class, Instant.class, String.class))
    );

    AggregateModel {
        requireNonNull(aggregateClass);
        requireNonNull(aggregateType);
        requireNonNull(stateType);
        requireNonNull(idAccessor);
        requireNonNull(aggregateEventHandlers);
    }

    static AggregateModel<?> inspect(Class<?> aggregateClass) {
        return inspectState(aggregateClass, stateType(aggregateClass));
    }

    private static Class<? extends Record> stateType(Class<?> aggregateClass) {
        var annotation = aggregateClass.getAnnotation(Aggregate.class);
        if (annotation == null || annotation.value().isBlank()) {
            throw new IllegalArgumentException("Invalid aggregate: must be annotated with @Aggregate and a stable type name: " + logClass(aggregateClass));
        }
        var states = stream(aggregateClass.getDeclaredClasses())
            .filter(type -> type.isAnnotationPresent(AggregateState.class))
            .toList();
        if (states.size() != 1 || !states.getFirst().isRecord()) {
            throw new IllegalArgumentException("Invalid aggregate: expected exactly one nested @AggregateState record in " + logClass(aggregateClass));
        }
        return states.getFirst().asSubclass(Record.class);
    }

    static <S extends Record> AggregateModel<S> inspect(Class<?> aggregateClass, Class<S> stateType) {
        var expected = stateType(aggregateClass);
        if (expected != stateType) {
            throw new IllegalArgumentException("Invalid state for %s: expected %s, found %s"
                .formatted(logClass(aggregateClass), logClass(expected), logClass(stateType)));
        }
        return inspectState(aggregateClass, stateType);
    }

    private static <S extends Record> AggregateModel<S> inspectState(Class<?> aggregateClass, Class<S> stateType) {
        var ids = stream(stateType.getRecordComponents())
            .filter(component -> component.isAnnotationPresent(AggregateId.class))
            .toList();
        if (ids.size() != 1 || !ids.getFirst().getAccessor().trySetAccessible()) {
            throw new IllegalArgumentException("Expected exactly one accessible @AggregateId record component in " + logClass(stateType));
        }
        var handlers = findAggregateEventHandlers(stateType);
        if (handlers.stream().noneMatch(handler -> Modifier.isStatic(handler.method().getModifiers()))) {
            throw new IllegalArgumentException("Expected a static @AggregateEventHandler to create " + logClass(stateType));
        }
        return new AggregateModel<>(aggregateClass, aggregateClass.getAnnotation(Aggregate.class).value(), stateType, ids.getFirst().getAccessor(), handlers);
    }

    Type aggregateIdType() {
        return idAccessor.getGenericReturnType();
    }

    Object aggregateId(S state) {
        try {
            var id = idAccessor.invoke(state);
            if (id == null) {
                throw new IllegalStateException("@AggregateId is null after applying the creation events: " + logMethod(idAccessor));
            }
            return id;
        } catch (InvocationTargetException e) {
            throw rethrow(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Failed to read @AggregateId: " + logMethod(idAccessor), e);
        }
    }

    void validateEventType(Type declared, boolean creation) {
        if (!(declared instanceof Class<?> eventType)) {
            throw new IllegalArgumentException("Expected an event class or interface on %s, found %s"
                .formatted(logClass(aggregateClass), declared.getTypeName()));
        }
        if (!Modifier.isAbstract(eventType.getModifiers())) {
            var matched = false;
            for (var handler : aggregateEventHandlers) {
                if (handler.eventType().isAssignableFrom(eventType)) {
                    handler.validateTransition(eventType, creation && !matched);
                    matched = true;
                }
            }
            if (!matched) {
                throw missingTransition(eventType);
            }
        }
        if (eventType.isSealed()) {
            for (var subtype : eventType.getPermittedSubclasses()) {
                validateEventType(subtype, creation);
            }
        }
    }

    boolean createsState(EventMessage<?> event) {
        return aggregateEventHandlers.stream().anyMatch(handler -> Modifier.isStatic(handler.method().getModifiers())
            && handler.eventType().isInstance(event.payload()));
    }

    S replay(S initial, List<EventMessage<?>> history) {
        var state = initial;
        for (var event : history) {
            state = apply(state, event);
        }
        return state;
    }

    S apply(S state, EventMessage<?> event) {
        var eventType = event.payload().getClass();
        var matched = false;
        for (var handler : aggregateEventHandlers) {
            if (!handler.eventType().isAssignableFrom(eventType)) {
                continue;
            }
            matched = true;
            handler.validateTransition(eventType, state == null);
            var next = stateType.cast(handler.apply(state, event));
            if (next == null) {
                throw new IllegalStateException("Expected a non-null state from " + logMethod(handler.method()));
            }
            var id = aggregateId(next);
            if (state != null && !aggregateId(state).equals(id)) {
                throw new IllegalStateException("Cannot change @AggregateId from %s to %s in %s"
                    .formatted(aggregateId(state), id, logMethod(handler.method())));
            }
            state = next;
        }
        if (!matched) {
            throw missingTransition(eventType);
        }
        return state;
    }

    private IllegalArgumentException missingTransition(Class<?> eventType) {
        return new IllegalArgumentException("Missing @AggregateEventHandler for %s in %s".formatted(logClass(eventType), logClass(stateType)));
    }

    private static List<AggregateEventHandlerMethod> findAggregateEventHandlers(Class<?> aggregateClass) {
        var handlers = stream(aggregateClass.getDeclaredMethods())
            .filter(method -> method.isAnnotationPresent(AggregateEventHandler.class))
            .map(AggregateModel::aggregateEventHandler)
            .sorted(comparingInt(AggregateEventHandlerMethod::order))
            .toList();

        for (var handler : handlers) {
            var overlappingHandlersWithSameOrder = handlers.stream()
                .filter(other -> handler.eventType().isAssignableFrom(other.eventType()))
                .filter(other -> handler.order() == other.order())
                .map(AggregateEventHandlerMethod::method)
                .toList();
            if (overlappingHandlersWithSameOrder.size() > 1) {
                throw new IllegalArgumentException("""
                    Aggregate event handlers with same order found:

                        Event:
                        %s

                        Methods:
                        %s
                    """.formatted(logClass(handler.eventType()), logMethods(overlappingHandlersWithSameOrder)));
            }
        }
        return handlers;
    }

    @SuppressWarnings("unchecked")
    private static AggregateEventHandlerMethod aggregateEventHandler(Method method) {
        validateHandler(method, EVENT_HANDLER_STRATEGIES);
        if (!method.trySetAccessible()) {
            throw new IllegalArgumentException("Invalid aggregate event handler: the method is not accessible: " + logMethod(method));
        }

        new ReturnTypeStrategy(method.getDeclaringClass()).validate(method);
        var parameters = method.getParameters();
        Class<Event> eventType = stream(parameters)
            .map(Parameter::getType)
            .filter(Event.class::isAssignableFrom)
            .map(type -> (Class<Event>) type)
            .findFirst()
            .orElseThrow();
        var order = method.getAnnotation(AggregateEventHandler.class).order();
        return new AggregateEventHandlerMethod(method, eventType, order, fromMethodParameters(eventType, parameters));
    }

    private record AggregateEventHandlerMethod(Method method, Class<? extends Event> eventType, int order, MessageArgumentBinder<Event, EventMessage<Event>> argumentBinder) {

        private AggregateEventHandlerMethod {
            requireNonNull(method);
            requireNonNull(eventType);
            requireNonNull(argumentBinder);
        }

        void validateTransition(Class<?> type, boolean creation) {
            if (Modifier.isStatic(method.getModifiers()) != creation) {
                throw new IllegalArgumentException("Expected %s @AggregateEventHandler for %s, found %s"
                    .formatted(creation ? "a static creation" : "an instance update", logClass(type), logMethod(method)));
            }
        }

        @SuppressWarnings("unchecked")
        Object apply(Object aggregate, EventMessage<?> eventMessage) {
            try {
                return method.invoke(aggregate, argumentBinder.toArguments((EventMessage<Event>) eventMessage));
            } catch (InvocationTargetException e) {
                throw rethrow(e.getCause());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Failed to invoke aggregate event handler: " + logMethod(method), e);
            }
        }
    }
}
