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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static app.dodb.smd.api.utils.ExceptionUtils.rethrow;
import static app.dodb.smd.api.utils.LoggingUtils.logMethod;
import static app.dodb.smd.api.utils.MessageArgumentBinder.fromMethodParameters;
import static app.dodb.smd.api.utils.handlerstrategy.HandlerValidationStrategy.validateHandler;
import static java.lang.reflect.Modifier.isStatic;
import static java.util.Arrays.stream;
import static java.util.Objects.requireNonNull;

record AnnotatedAggregateEventHandler<S extends Record, E extends Event>(Method method, Class<E> eventType, int order, MessageArgumentBinder<E, EventMessage<E>> argumentBinder) {

    static <S extends Record> AggregateEventHandlerRegistry<S> from(Class<S> stateType) {
        var validationStrategies = List.<HandlerValidationStrategy>of(
            new AtLeastOneParameterStrategy(),
            new ExactlyOneAssignableParameterStrategy(Event.class),
            new AtMostOneAssignableParameterStrategy(MessageId.class),
            new AtMostOneAssignableParameterStrategy(Metadata.class),
            new AtMostOneAssignableParameterStrategy(Principal.class),
            new AtMostOneAssignableParameterStrategy(Instant.class),
            new MetadataValueParameterStrategy(),
            new AllowedParameterTypesStrategy(
                Set.of(Event.class, MessageId.class, Metadata.class, Principal.class, Instant.class, String.class)
            ),
            new ReturnTypeStrategy(stateType)
        );

        var creationHandlers = new ArrayList<AnnotatedAggregateEventHandler<S, ?>>();
        var updateHandlers = new ArrayList<AnnotatedAggregateEventHandler<S, ?>>();
        for (var method : stateType.getDeclaredMethods()) {
            if (!method.isAnnotationPresent(AggregateEventHandler.class)) {
                continue;
            }

            validateHandler(method, validationStrategies);
            if (!method.trySetAccessible()) {
                throw new IllegalArgumentException("Invalid aggregate event handler: the method is not accessible: " + logMethod(method));
            }

            var eventType = stream(method.getParameterTypes())
                .filter(Event.class::isAssignableFrom)
                .findFirst()
                .orElseThrow()
                .asSubclass(Event.class);
            if (isStatic(method.getModifiers())) {
                creationHandlers.add(new AnnotatedAggregateEventHandler<>(method, eventType));
            } else {
                updateHandlers.add(new AnnotatedAggregateEventHandler<>(method, eventType));
            }
        }
        return new AggregateEventHandlerRegistry<>(stateType, creationHandlers, updateHandlers);
    }

    private AnnotatedAggregateEventHandler(Method method, Class<E> eventType) {
        this(method, eventType, method.getAnnotation(AggregateEventHandler.class).order(), fromMethodParameters(eventType, method.getParameters()));
    }

    AnnotatedAggregateEventHandler {
        requireNonNull(method);
        requireNonNull(eventType);
        requireNonNull(argumentBinder);
    }

    boolean createsState() {
        return isStatic(method.getModifiers());
    }

    boolean handles(Class<?> type) {
        return eventType.isAssignableFrom(type);
    }

    @SuppressWarnings("unchecked")
    S handle(S state, EventMessage<?> eventMessage) {
        try {
            var next = (S) method.invoke(state, argumentBinder.toArguments((EventMessage<E>) eventMessage));
            if (next == null) {
                throw new IllegalStateException("""
                    Invalid aggregate event handler: the method must return a non-null state.

                        Method:
                        %s
                    """.formatted(logMethod(method)));
            }
            return next;
        } catch (InvocationTargetException e) {
            throw rethrow(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Failed to invoke aggregate event handler: " + logMethod(method), e);
        }
    }

    @Override
    public String toString() {
        return "@AggregateEventHandler " + logMethod(method);
    }
}
