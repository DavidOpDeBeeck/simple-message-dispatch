package app.dodb.smd.aggregate;

import app.dodb.smd.api.command.Command;
import app.dodb.smd.api.command.CommandHandler;
import app.dodb.smd.api.command.CommandHandlerBehaviour;
import app.dodb.smd.api.command.CommandHandlerRegistry;
import app.dodb.smd.api.framework.ObjectCreator;

import java.util.HashSet;
import java.util.Set;

import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static app.dodb.smd.api.utils.LoggingUtils.logMethods;
import static java.util.Arrays.stream;

public sealed interface AnnotatedAggregateCommandHandler<R, C extends Command<R>> extends CommandHandlerBehaviour<R, C>
    permits StaticAggregateCommandHandler {

    static <S extends Record> CommandHandlerRegistry from(AggregateRepository<S> repository, ObjectCreator objectCreator) {
        var aggregateClass = repository.model().aggregateClass();
        var plainCommandHandlers = stream(aggregateClass.getDeclaredMethods())
            .filter(method -> method.isAnnotationPresent(CommandHandler.class))
            .toList();
        if (!plainCommandHandlers.isEmpty()) {
            throw new IllegalArgumentException("""
                Invalid aggregate command handler: aggregates handle commands with @AggregateCommandHandler instead of @CommandHandler.
                
                    Methods:
                    %s
                """.formatted(logMethods(plainCommandHandlers)));
        }

        Set<CommandHandlerBehaviour<?, ?>> handlers = new HashSet<>();
        var hasCreator = false;
        for (var method : aggregateClass.getDeclaredMethods()) {
            if (method.isAnnotationPresent(AggregateCommandHandler.class)) {
                var handler = StaticAggregateCommandHandler.of(repository, method, objectCreator);
                hasCreator |= handler.targetAggregateId().isEmpty();
                handlers.add(handler);
            }
        }
        if (!hasCreator) {
            throw new IllegalArgumentException("Expected an @AggregateCommandHandler with AggregateCreator on " + logClass(aggregateClass));
        }
        return new CommandHandlerRegistry(handlers);
    }
}
