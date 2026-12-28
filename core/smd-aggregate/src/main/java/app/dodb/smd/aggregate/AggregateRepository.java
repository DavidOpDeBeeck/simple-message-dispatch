package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.framework.TransactionProvider;
import app.dodb.smd.api.metadata.MetadataFactory;

import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

public class AggregateRepository<S extends Record> {

    private final AggregateModel<S> model;
    private final AggregatePersistence<S> persistence;
    private final TransactionProvider transactionProvider;
    private final MetadataFactory metadataFactory;

    AggregateRepository(AggregateModel<S> model, AggregatePersistence<S> persistence,
                        TransactionProvider transactionProvider, MetadataFactory metadataFactory) {
        this.model = requireNonNull(model);
        this.persistence = requireNonNull(persistence);
        this.transactionProvider = requireNonNull(transactionProvider);
        this.metadataFactory = requireNonNull(metadataFactory);
    }

    public <C extends Event, E extends Event> S create(Consumer<AggregateCreator<S, C, E>> creating) {
        return transactionProvider.doInTransaction(() -> {
            var context = new CommandAggregateContext<S, E>(model, metadataFactory);
            try (context) {
                creating.accept(context::create);
            }
            return save(context, 0);
        });
    }

    public <R, E extends Event> R update(Object aggregateId, Function<AggregateContext<S, E>, R> updating) {
        var subject = model.subjectForId(aggregateId);
        return transactionProvider.doInTransaction(() -> {
            var loaded = persistence.load(subject).orElseThrow(() -> new AggregateNotFoundException(subject.type(), subject.id()));
            if (!aggregateId.equals(model.aggregateId(loaded.state()))) {
                throw new IllegalStateException("Loaded @AggregateId does not match " + subject);
            }
            var context = new CommandAggregateContext<S, E>(model, metadataFactory, subject, loaded.state());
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
            persistence.save(new AggregateChange<>(context.subject(), version, state, events));
        }
        return state;
    }
}
