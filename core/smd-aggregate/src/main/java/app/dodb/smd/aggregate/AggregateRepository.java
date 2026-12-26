package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.metadata.MetadataFactory;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

public class AggregateRepository<S extends Record> {

    private final AggregateModel<S> model;
    private final AggregatePersistence<S> persistence;
    private final MetadataFactory metadataFactory;

    AggregateRepository(AggregateModel<S> model, AggregatePersistence<S> persistence, MetadataFactory metadataFactory) {
        this.model = requireNonNull(model);
        this.persistence = requireNonNull(persistence);
        this.metadataFactory = requireNonNull(metadataFactory);
    }

    AggregateModel<S> model() {
        return model;
    }

    public <C extends Event, E extends Event> S create(Consumer<AggregateCreator<S, C, E>> creating) {
        return this.<E>createWithContext(context -> creating.accept(context::create));
    }

    <E extends Event> S createWithContext(Consumer<CommandAggregateContext<S, E>> creating) {
        return persistence.transactionProvider().doInTransaction(() -> {
            var context = new CommandAggregateContext<S, E>(model, metadataFactory, null);
            try (context) {
                creating.accept(context);
            }
            return save(context, 0);
        });
    }

    public <R, E extends Event> R update(Object aggregateId, Function<AggregateContext<S, E>, R> updating) {
        var subject = new Subject(model.aggregateType(), aggregateId.toString());
        return persistence.transactionProvider().doInTransaction(() -> {
            var loaded = persistence.load(subject).orElseThrow(() -> new AggregateNotFoundException(subject.type(), subject.id()));
            if (!aggregateId.equals(model.aggregateId(loaded.state()))) {
                throw new IllegalStateException("Loaded @AggregateId does not match " + subject);
            }
            var context = new CommandAggregateContext<S, E>(model, metadataFactory, loaded.state());
            R result;
            try (context) {
                result = updating.apply(context);
            }
            save(context, loaded.version());
            return result;
        });
    }

    private S save(CommandAggregateContext<S, ?> context, long version) {
        var state = context.resultingState();
        var events = context.events();
        if (!events.isEmpty()) {
            var subject = new Subject(model.aggregateType(), model.aggregateId(state).toString());
            validateSubjects(subject, events);
            persistence.save(subject, version, state, events);
        }
        return state;
    }

    static void validateSubjects(Subject subject, List<EventMessage<?>> events) {
        for (var event : events) {
            if (event.subject().filter(declared -> !declared.equals(subject)).isPresent()) {
                throw new IllegalArgumentException("""
                    Invalid aggregate event: a declared @SubjectId must resolve to the aggregate's type and ID.
                    Expected %s for %s, found %s
                    """.formatted(subject, event.payload().getClass().getName(), event.subject().orElseThrow()));
            }
        }
    }
}
