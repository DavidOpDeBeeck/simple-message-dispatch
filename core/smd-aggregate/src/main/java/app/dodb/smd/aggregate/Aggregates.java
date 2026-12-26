package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.metadata.MetadataFactory;

import java.util.Set;

import static java.util.Objects.requireNonNull;

public class Aggregates {

    private final AggregatesSpec spec = new AggregatesSpec();
    private final EventPublisher eventPublisher;
    private final MetadataFactory metadataFactory;

    public Aggregates(AggregatesConfigurer configurer, EventPublisher eventPublisher, MetadataFactory metadataFactory) {
        this.eventPublisher = requireNonNull(eventPublisher);
        this.metadataFactory = requireNonNull(metadataFactory);
        requireNonNull(configurer).configure(spec);
    }

    void validate(Set<Class<?>> located) {
        spec.validate(located);
    }

    public AggregateRepository<?> repository(Class<?> aggregateClass) {
        return repository(AggregateModel.inspect(aggregateClass));
    }

    public <S extends Record> AggregateRepository<S> repository(Class<?> aggregateClass, Class<S> stateType) {
        return repository(AggregateModel.inspect(aggregateClass, stateType));
    }

    private <S extends Record> AggregateRepository<S> repository(AggregateModel<S> model) {
        var persistence = new EventSourcedPersistence<>(model, spec.store(model.aggregateClass()), eventPublisher);
        return new AggregateRepository<>(model, persistence, metadataFactory);
    }
}
