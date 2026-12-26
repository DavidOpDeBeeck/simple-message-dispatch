package app.dodb.smd.aggregate;

import app.dodb.smd.aggregate.AggregateTestResult.Outcome.Failed;
import app.dodb.smd.aggregate.AggregateTestResult.Outcome.Succeeded;
import app.dodb.smd.aggregate.AggregateTestResult.Outcome;
import app.dodb.smd.api.command.Command;
import app.dodb.smd.api.command.bus.CommandBus;
import app.dodb.smd.api.command.bus.CommandBusSpec;
import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.ObjectCreator;
import app.dodb.smd.api.framework.Provider;
import app.dodb.smd.api.framework.TransactionProvider;
import app.dodb.smd.api.metadata.MetadataFactory;
import app.dodb.smd.api.metadata.principal.PrincipalProvider;
import app.dodb.smd.api.metadata.principal.SimplePrincipalProvider;
import app.dodb.smd.api.metadata.time.SystemTimeProvider;
import app.dodb.smd.api.metadata.time.TimeProvider;
import app.dodb.smd.serialization.EventSerializer;
import app.dodb.smd.test.NoOpTransactionProvider;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static app.dodb.smd.api.utils.LoggingUtils.logClass;
import static java.util.Objects.requireNonNull;

public class AggregateTestFixture<A> {

    private final FixtureStream<?> stream;
    private final MetadataFactory metadataFactory;
    private final Map<Class<?>, Object> collaborators;
    private final CommandBus commandBus;

    private AggregateTestFixture(Builder<A> builder) {
        this.metadataFactory = new MetadataFactory(builder.principalProvider, builder.timeProvider);
        this.collaborators = Map.copyOf(builder.collaborators);
        var model = AggregateModel.inspect(builder.aggregateClass);
        this.stream = new FixtureStream<>(model, builder.eventSerializer);
        this.commandBus = CommandBusSpec.withoutDefaults()
            .time(builder.timeProvider)
            .principal(builder.principalProvider)
            .commandHandlers(() -> AnnotatedAggregateCommandHandler.from(stream.repository(metadataFactory), new RegisteredCollaborators()))
            .create();
    }

    public static <A> AggregateTestFixture<A> of(Class<A> aggregateClass) {
        return builder(aggregateClass).build();
    }

    public static <A> Builder<A> builder(Class<A> aggregateClass) {
        return new Builder<>(aggregateClass);
    }

    public AggregateTestFixture<A> givenNoPriorActivity() {
        return this;
    }

    public AggregateTestFixture<A> givenState(Record state) {
        stream.seed(state);
        return this;
    }

    public AggregateTestFixture<A> given(Event... events) {
        var messages = Stream.of(events)
            .<EventMessage<?>>map(event -> EventMessage.from(event, metadataFactory.createScope().metadata()))
            .toList();
        stream.given(messages);
        return this;
    }

    public AggregateTestFixture<A> givenCommands(Command<?>... commands) {
        for (var command : commands) {
            commandBus.send(command);
        }
        return this;
    }

    public <R> AggregateTestResult<A, R> when(Command<R> command) {
        var appendedBefore = stream.events.size();
        Outcome<R> outcome;
        try {
            outcome = new Succeeded<>(commandBus.send(command));
        } catch (MultipleAggregatesException e) {
            throw e;
        } catch (Exception e) {
            outcome = new Failed<>(e);
        }

        var events = stream.events.subList(appendedBefore, stream.events.size()).stream()
            .<Event>map(EventMessage::payload)
            .toList();
        return new AggregateTestResult<>(events, outcome, Optional.ofNullable(stream.state));
    }

    private static class MultipleAggregatesException extends IllegalArgumentException {

        MultipleAggregatesException(Object first, Object second) {
            super("Invalid fixture use: the fixture tests one aggregate. IDs: %s, %s".formatted(first, second));
        }
    }

    private static class FixtureStream<S extends Record> implements AggregatePersistence<S> {

        private final TransactionProvider transactionProvider = new NoOpTransactionProvider();
        private final AggregateModel<S> model;
        private final Optional<EventSerializer> serializer;
        private final List<EventMessage<?>> events = new ArrayList<>();
        private S state;

        private FixtureStream(AggregateModel<S> model, Optional<EventSerializer> serializer) {
            this.model = requireNonNull(model);
            this.serializer = requireNonNull(serializer);
        }

        AggregateRepository<S> repository(MetadataFactory metadataFactory) {
            return new AggregateRepository<>(model, this, metadataFactory);
        }

        void seed(Record seed) {
            if (state != null || !model.stateType().isInstance(seed)) {
                throw new IllegalArgumentException("Expected initial state %s before any other activity for %s"
                    .formatted(logClass(model.stateType()), logClass(model.aggregateClass())));
            }
            var initial = model.stateType().cast(seed);
            model.aggregateId(initial);
            state = initial;
        }

        void given(List<EventMessage<?>> messages) {
            if (messages.isEmpty()) {
                return;
            }
            var next = model.replay(model.createsState(messages.getFirst()) ? null : state, messages);
            var subject = new Subject(model.aggregateType(), model.aggregateId(next).toString());
            AggregateRepository.validateSubjects(subject, messages);
            save(subject, events.size(), next, messages);
        }

        @Override
        public TransactionProvider transactionProvider() {
            return transactionProvider;
        }

        @Override
        public Optional<Loaded<S>> load(Subject subject) {
            if (state == null || !model.aggregateId(state).toString().equals(subject.id())) {
                return Optional.empty();
            }
            return Optional.of(new Loaded<>(state, events.size()));
        }

        @Override
        public void save(Subject subject, long expectedVersion, S next, List<EventMessage<?>> messages) {
            if (state != null && !model.aggregateId(state).equals(model.aggregateId(next))) {
                throw new MultipleAggregatesException(model.aggregateId(state), model.aggregateId(next));
            }
            if (state != null && (expectedVersion != events.size() || messages.stream().anyMatch(model::createsState))) {
                throw new ConcurrentAggregateChangeException(subject, expectedVersion);
            }
            var stored = messages.stream()
                .<EventMessage<?>>map(event -> new EventMessage<>(event.messageId(), Optional.of(subject), event.payload(), event.metadata()))
                .map(this::roundTrip)
                .toList();
            state = serializer.isPresent() ? model.replay(state, stored) : next;
            events.addAll(stored);
        }

        private EventMessage<?> roundTrip(EventMessage<?> event) {
            if (serializer.isEmpty()) {
                return event;
            }
            var eventSerializer = serializer.get();
            return eventSerializer.deserialize(eventSerializer.serialize(event));
        }
    }

    private class RegisteredCollaborators implements ObjectCreator {

        @Override
        public <T> Provider<T> create(Class<T> clazz) {
            return new Provider<>() {

                // An AssertionError, so when(...) does not record a missing collaborator as the command's exception.
                @Override
                public T get() {
                    if (!collaborators.containsKey(clazz)) {
                        throw new AssertionError("""
                            Missing aggregate collaborator: register it with collaborator(type, collaborator) on the fixture builder.

                                Type:
                                %s
                            """.formatted(logClass(clazz)));
                    }
                    return clazz.cast(collaborators.get(clazz));
                }

                @Override
                public Class<?> getType() {
                    return clazz;
                }
            };
        }
    }

    public static class Builder<A> {

        private final Class<A> aggregateClass;
        private final Map<Class<?>, Object> collaborators = new HashMap<>();
        private Optional<EventSerializer> eventSerializer = Optional.empty();
        private TimeProvider timeProvider = new SystemTimeProvider();
        private PrincipalProvider principalProvider = new SimplePrincipalProvider();

        private Builder(Class<A> aggregateClass) {
            this.aggregateClass = requireNonNull(aggregateClass);
        }

        public Builder<A> eventSerializer(EventSerializer eventSerializer) {
            this.eventSerializer = Optional.of(eventSerializer);
            return this;
        }

        public <T> Builder<A> collaborator(Class<T> type, T collaborator) {
            collaborators.put(type, collaborator);
            return this;
        }

        public Builder<A> time(TimeProvider timeProvider) {
            this.timeProvider = timeProvider;
            return this;
        }

        public Builder<A> principal(PrincipalProvider principalProvider) {
            this.principalProvider = principalProvider;
            return this;
        }

        public AggregateTestFixture<A> build() {
            return new AggregateTestFixture<>(this);
        }
    }
}
