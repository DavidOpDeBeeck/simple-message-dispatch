package app.dodb.smd.aggregate;

import app.dodb.smd.api.command.Command;
import app.dodb.smd.api.command.CommandMessage;
import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.framework.ObjectCreator;
import app.dodb.smd.api.utils.handlerstrategy.MessageReturnTypeStrategy;
import app.dodb.smd.api.utils.handlerstrategy.ReturnTypeStrategy;
import com.google.common.primitives.Primitives;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Optional;

import static app.dodb.smd.api.utils.ExceptionUtils.rethrow;
import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static app.dodb.smd.api.utils.LoggingUtils.logMethod;
import static app.dodb.smd.api.utils.TypeUtils.haveSameBounds;
import static app.dodb.smd.api.utils.TypeUtils.resolveGenericType;
import static java.util.Objects.requireNonNull;

record StaticAggregateCommandHandler<R, C extends Command<R>, S extends Record>(AggregateRepository<S> repository,
                                                                                Method method,
                                                                                Class<C> commandType,
                                                                                Optional<TargetAggregateIdAccessor> targetAggregateId,
                                                                                AggregateCommandArguments<R, C> arguments)
    implements AnnotatedAggregateCommandHandler<R, C> {

    StaticAggregateCommandHandler {
        requireNonNull(repository);
        requireNonNull(method);
        requireNonNull(commandType);
        requireNonNull(targetAggregateId);
        requireNonNull(arguments);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static <S extends Record> StaticAggregateCommandHandler<?, ?, S> of(AggregateRepository<S> repository, Method method, ObjectCreator objectCreator) {
        Class commandType = AggregateCommandArguments.commandType(method);
        if (!Modifier.isStatic(method.getModifiers())) {
            throw new IllegalArgumentException("Expected a static @AggregateCommandHandler: " + logMethod(method));
        }

        var contextIndex = AggregateCommandArguments.contextIndex(method, repository.model());
        var target = TargetAggregateIdAccessor.find(commandType);
        var idType = repository.model().aggregateIdType();
        if (method.getParameterTypes()[contextIndex] == AggregateCreator.class) {
            if (target.isPresent()) {
                throw new IllegalArgumentException("Invalid AggregateCreator handler %s: a creating command must not declare @TargetAggregateId: %s"
                    .formatted(logMethod(method), logClass(commandType)));
            }
            new ReturnTypeStrategy(void.class).validate(method);
            var resultType = resolveGenericType(commandType, Command.class);
            var expected = idType instanceof Class<?> type ? Primitives.unwrap(type) : idType;
            if (!haveSameBounds(expected, resultType)) {
                throw new IllegalArgumentException("Invalid handler %s: a creating command must return the @AggregateId of type %s, found %s"
                    .formatted(logMethod(method), logClass(idType), logClass(resultType)));
            }
        } else {
            var accessor = target.orElseThrow(() -> new IllegalArgumentException(
                "Invalid AggregateContext handler %s: the command must declare @TargetAggregateId: %s".formatted(logMethod(method), logClass(commandType))));
            new MessageReturnTypeStrategy(Command.class).validate(method);
            var targetType = accessor.accessor().getGenericReturnType();
            if (!haveSameBounds(idType, targetType)) {
                throw new IllegalArgumentException("Invalid handler %s: the @TargetAggregateId must have the type of the @AggregateId. Expected %s, found %s"
                    .formatted(logMethod(method), logClass(idType), logClass(targetType)));
            }
        }
        return new StaticAggregateCommandHandler<>(repository, method, commandType, target, AggregateCommandArguments.from(method, commandType, contextIndex, objectCreator));
    }

    @Override
    @SuppressWarnings("unchecked")
    public R handle(CommandMessage<R, C> commandMessage) {
        if (targetAggregateId.isEmpty()) {
            var state = repository.create(creator -> invoke(arguments.toArguments(commandMessage, creator)));
            return (R) repository.model().aggregateId(state);
        }
        var id = targetAggregateId.get().resolve(commandMessage.payload());
        return repository.<R, Event>update(id, context -> invoke(arguments.toArguments(commandMessage, context)));
    }

    @Override
    public String toString() {
        return "@AggregateCommandHandler " + logMethod(method);
    }

    @SuppressWarnings("unchecked")
    private R invoke(Object[] arguments) {
        try {
            return (R) method.invoke(null, arguments);
        } catch (InvocationTargetException e) {
            throw rethrow(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Failed to invoke aggregate command handler: " + logMethod(method), e);
        }
    }
}
