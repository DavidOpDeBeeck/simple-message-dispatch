package app.dodb.smd.aggregate;

import app.dodb.smd.api.command.Command;
import app.dodb.smd.api.command.CommandMessage;
import app.dodb.smd.api.framework.ObjectCreator;
import app.dodb.smd.api.framework.Provider;
import app.dodb.smd.api.message.MessageId;
import app.dodb.smd.api.metadata.Metadata;
import app.dodb.smd.api.metadata.principal.Principal;
import app.dodb.smd.api.utils.MessageArgumentBinder;
import app.dodb.smd.api.utils.handlerstrategy.AtLeastOneParameterStrategy;
import app.dodb.smd.api.utils.handlerstrategy.AtMostOneAssignableParameterStrategy;
import app.dodb.smd.api.utils.handlerstrategy.ExactlyOneAssignableParameterStrategy;
import app.dodb.smd.api.utils.handlerstrategy.HandlerValidationStrategy;
import app.dodb.smd.api.utils.handlerstrategy.MetadataValueParameterStrategy;
import app.dodb.smd.api.utils.handlerstrategy.PublicStrategy;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static app.dodb.smd.api.utils.LoggingUtils.logMethod;
import static app.dodb.smd.api.utils.MessageArgumentBinder.fromMethodParameters;
import static app.dodb.smd.api.utils.handlerstrategy.HandlerValidationStrategy.validateHandler;
import static java.util.Arrays.stream;
import static java.util.Objects.requireNonNull;

record AggregateCommandArguments<R, C extends Command<R>>(MessageArgumentBinder<C, CommandMessage<R, C>> messageArguments,
                                                          int contextIndex,
                                                          List<Collaborator> collaborators) {

    private static final List<HandlerValidationStrategy> HANDLER_VALIDATION_STRATEGIES = List.of(
        new PublicStrategy(),
        new AtLeastOneParameterStrategy(),
        new ExactlyOneAssignableParameterStrategy(Command.class),
        new AtMostOneAssignableParameterStrategy(MessageId.class),
        new AtMostOneAssignableParameterStrategy(Metadata.class),
        new AtMostOneAssignableParameterStrategy(Principal.class),
        new AtMostOneAssignableParameterStrategy(Instant.class),
        new MetadataValueParameterStrategy()
    );

    private static final Set<Class<?>> MESSAGE_PARAMETER_TYPES =
        Set.of(Command.class, AggregateCreator.class, AggregateContext.class, MessageId.class, Metadata.class, Principal.class, Instant.class, String.class);

    AggregateCommandArguments {
        requireNonNull(messageArguments);
        requireNonNull(collaborators);
    }

    static <R, C extends Command<R>> AggregateCommandArguments<R, C> from(Method handler, Class<C> commandType, int contextIndex, ObjectCreator objectCreator) {
        var parameters = handler.getParameters();
        var collaborators = IntStream.range(0, parameters.length)
            .filter(index -> MESSAGE_PARAMETER_TYPES.stream().noneMatch(type -> type.isAssignableFrom(parameters[index].getType())))
            .mapToObj(index -> new Collaborator(index, objectCreator.create(parameters[index].getType())))
            .toList();
        return new AggregateCommandArguments<>(fromMethodParameters(commandType, parameters), contextIndex, collaborators);
    }

    private static boolean isContext(Parameter parameter) {
        return AggregateCreator.class.isAssignableFrom(parameter.getType()) || AggregateContext.class.isAssignableFrom(parameter.getType());
    }

    static int contextIndex(Method method, AggregateModel<?> model) {
        var parameters = method.getParameters();
        var indices = IntStream.range(0, parameters.length).filter(index -> isContext(parameters[index])).toArray();
        if (indices.length != 1) {
            throw new IllegalArgumentException("Expected exactly one AggregateCreator or AggregateContext on %s, found %d"
                .formatted(logMethod(method), indices.length));
        }
        var context = parameters[indices[0]];
        if ((context.getType() != AggregateCreator.class && context.getType() != AggregateContext.class)
            || !(context.getParameterizedType() instanceof ParameterizedType type)
            || type.getActualTypeArguments()[0] != model.stateType()) {
            throw new IllegalArgumentException("Expected %s with state %s on %s, found %s"
                .formatted(context.getType().getSimpleName(), logClass(model.stateType()), logMethod(method), context.getParameterizedType()));
        }
        var types = type.getActualTypeArguments();
        var changes = types[types.length - 1];
        if (!(method.getGenericReturnType() instanceof ParameterizedType result)
            || result.getRawType() != AggregateContext.class
            || result.getActualTypeArguments()[0] != model.stateType()
            || !result.getActualTypeArguments()[1].equals(changes)) {
            throw new IllegalArgumentException("Invalid handler %s: expected return type AggregateContext<%s, %s>, found %s"
                .formatted(logMethod(method), logClass(model.stateType()), changes.getTypeName(), method.getGenericReturnType().getTypeName()));
        }
        if (context.getType() == AggregateCreator.class) {
            model.validateEventType(types[1], true);
        }
        model.validateEventType(changes, false);
        return indices[0];
    }

    @SuppressWarnings("unchecked")
    static Class<? extends Command<?>> commandType(Method handler) {
        validateHandler(handler, HANDLER_VALIDATION_STRATEGIES);
        if (!handler.trySetAccessible()) {
            throw new IllegalArgumentException("Invalid aggregate command handler: the handler is not accessible: " + logMethod(handler));
        }
        return stream(handler.getParameters())
            .map(Parameter::getType)
            .filter(Command.class::isAssignableFrom)
            .map(type -> (Class<? extends Command<?>>) type)
            .findFirst()
            .orElseThrow();
    }

    Object[] toArguments(CommandMessage<R, C> commandMessage, Object context) {
        var arguments = messageArguments.toArguments(commandMessage);
        arguments[contextIndex] = context;
        collaborators.forEach(collaborator -> arguments[collaborator.index()] = collaborator.provider().get());
        return arguments;
    }

    record Collaborator(int index, Provider<?> provider) {

        Collaborator {
            requireNonNull(provider);
        }
    }
}
