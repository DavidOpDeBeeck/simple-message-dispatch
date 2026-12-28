package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

import static app.dodb.smd.api.utils.ExceptionUtils.rethrow;
import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static app.dodb.smd.api.utils.LoggingUtils.logMethod;
import static java.util.Arrays.stream;
import static java.util.Objects.requireNonNull;

record AggregateModel<S extends Record>(Class<?> aggregateClass, String aggregateType, Class<S> stateType, Method idAccessor,
                                        AggregateEventHandlerRegistry<S> eventHandlers) {

    AggregateModel {
        requireNonNull(aggregateClass);
        requireNonNull(aggregateType);
        requireNonNull(stateType);
        requireNonNull(idAccessor);
        requireNonNull(eventHandlers);
    }

    static AggregateModel<?> inspect(Class<?> aggregateClass) {
        return new AggregateModel<>(aggregateClass, findAggregateType(aggregateClass), findStateType(aggregateClass));
    }

    private AggregateModel(Class<?> aggregateClass, String aggregateType, Class<S> stateType) {
        this(aggregateClass, aggregateType, stateType, findIdAccessor(stateType), AnnotatedAggregateEventHandler.from(stateType));
    }

    private static String findAggregateType(Class<?> aggregateClass) {
        var annotation = aggregateClass.getAnnotation(Aggregate.class);
        if (annotation == null || annotation.value().isBlank()) {
            throw new IllegalArgumentException("""
                Invalid aggregate: the class must be annotated with @Aggregate and a stable type name.

                    Aggregate:
                    %s
                """.formatted(logClass(aggregateClass)));
        }
        return annotation.value();
    }

    private static Class<? extends Record> findStateType(Class<?> aggregateClass) {
        var states = stream(aggregateClass.getDeclaredClasses())
            .filter(type -> type.isAnnotationPresent(AggregateState.class))
            .toList();
        if (states.size() != 1 || !states.getFirst().isRecord()) {
            throw new IllegalArgumentException("""
                Invalid aggregate: exactly one nested @AggregateState record must be declared.

                    Aggregate:
                    %s
                """.formatted(logClass(aggregateClass)));
        }
        return states.getFirst().asSubclass(Record.class);
    }

    private static Method findIdAccessor(Class<? extends Record> stateType) {
        var ids = stream(stateType.getRecordComponents())
            .filter(component -> component.isAnnotationPresent(AggregateId.class))
            .toList();
        if (ids.size() != 1 || !ids.getFirst().getAccessor().trySetAccessible()) {
            throw new IllegalArgumentException("""
                Invalid aggregate state: exactly one accessible @AggregateId record component must be declared.

                    State:
                    %s
                """.formatted(logClass(stateType)));
        }
        return ids.getFirst().getAccessor();
    }

    Object aggregateId(S state) {
        try {
            var id = idAccessor.invoke(state);
            if (id == null) {
                throw new IllegalStateException("""
                    Invalid aggregate state: @AggregateId must not be null.

                        Accessor:
                        %s
                    """.formatted(logMethod(idAccessor)));
            }
            return id;
        } catch (InvocationTargetException e) {
            throw rethrow(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Failed to read @AggregateId: " + logMethod(idAccessor), e);
        }
    }

    Subject subject(S state) {
        return subjectForId(aggregateId(state));
    }

    Subject subjectForId(Object aggregateId) {
        return new Subject(aggregateType, aggregateId.toString());
    }

    S replay(S initial, List<EventMessage<?>> history) {
        var events = history.iterator();
        var state = initial;
        if (state == null && events.hasNext()) {
            state = create(events.next());
        }
        while (events.hasNext()) {
            state = update(state, events.next());
        }
        return state;
    }

    S create(EventMessage<?> event) {
        var handlers = eventHandlers.creationHandlersFor(event.payload().getClass());
        var initial = handlers.getFirst().handle(null, event);
        return update(initial, event, handlers.subList(1, handlers.size()));
    }

    S update(S state, EventMessage<?> event) {
        return update(state, event, eventHandlers.updateHandlersFor(event.payload().getClass()));
    }

    private S update(S state, EventMessage<?> event, List<AnnotatedAggregateEventHandler<S, ?>> handlers) {
        var expectedId = aggregateId(state);
        for (var handler : handlers) {
            var next = handler.handle(state, event);
            var id = aggregateId(next);
            if (!expectedId.equals(id)) {
                throw new IllegalStateException("""
                    Invalid aggregate event handler: the method must preserve @AggregateId.

                        Method:
                        %s

                        Expected:
                        %s

                        Found:
                        %s
                    """.formatted(logMethod(handler.method()), expectedId, id));
            }
            state = next;
        }
        return state;
    }
}
