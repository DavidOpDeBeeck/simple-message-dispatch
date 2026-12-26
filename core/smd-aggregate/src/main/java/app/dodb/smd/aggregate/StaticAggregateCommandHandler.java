package app.dodb.smd.aggregate;

import app.dodb.smd.api.command.Command;
import app.dodb.smd.api.command.CommandMessage;
import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.framework.ObjectCreator;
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
        } else {
            var accessor = target.orElseThrow(() -> new IllegalArgumentException(
                "Invalid AggregateContext handler %s: the command must declare @TargetAggregateId: %s".formatted(logMethod(method), logClass(commandType))));
            var targetType = accessor.accessor().getGenericReturnType();
            if (!haveSameBounds(idType, targetType)) {
                throw new IllegalArgumentException("Invalid handler %s: the @TargetAggregateId must have the type of the @AggregateId. Expected %s, found %s"
                    .formatted(logMethod(method), logClass(idType), logClass(targetType)));
            }
        }
        var resultType = resolveGenericType(commandType, Command.class);
        var expected = idType instanceof Class<?> type ? Primitives.unwrap(type) : idType;
        if (!haveSameBounds(expected, resultType)) {
            throw new IllegalArgumentException("Invalid handler %s: command %s must return the @AggregateId of type %s, found %s"
                .formatted(logMethod(method), logClass(commandType), logClass(idType), logClass(resultType)));
        }
        return new StaticAggregateCommandHandler<>(repository, method, commandType, target, AggregateCommandArguments.from(method, commandType, contextIndex, objectCreator));
    }

    @Override
    @SuppressWarnings("unchecked")
    public R handle(CommandMessage<R, C> commandMessage) {
        S state;
        if (targetAggregateId.isEmpty()) {
            state = repository.createWithContext(context -> {
                AggregateCreator<S, Event, Event> creator = context::create;
                invoke(commandMessage, creator, context);
            });
        } else {
            var id = targetAggregateId.get().resolve(commandMessage.payload());
            state = repository.update(id, context -> {
                invoke(commandMessage, context, context);
                return context.state();
            });
        }
        return (R) repository.model().aggregateId(state);
    }

    @Override
    public String toString() {
        return "@AggregateCommandHandler " + logMethod(method);
    }

    private void invoke(CommandMessage<R, C> command, Object parameter, AggregateContext<S, Event> context) {
        try {
            var result = method.invoke(null, arguments.toArguments(command, parameter));
            if (result != context) {
                throw new IllegalStateException("Expected %s to return the AggregateContext for this command, found %s"
                    .formatted(logMethod(method), result == null ? "null" : "another context"));
            }
        } catch (InvocationTargetException e) {
            throw rethrow(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Failed to invoke aggregate command handler: " + logMethod(method), e);
        }
    }
}
