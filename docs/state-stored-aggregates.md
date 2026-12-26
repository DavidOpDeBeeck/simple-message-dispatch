# State-stored aggregates

Use state storage when commands need the latest state and other handlers need the events, but the aggregate can live without a replayable history.
The [command and transition handlers](event-store.md#event-sourced-aggregates) and [fixture](event-store.md#test-aggregates) stay the same.
A command can only change the state by applying events. SMD loads a record for updates and saves the final record once per command that emitted events.

## PostgreSQL and Spring Boot

Install JDBC, PostgreSQL and Jackson 3. Copy [aggregate-state-schema.sql](../core/smd-aggregate/src/main/resources/db/smd/aggregate-state-schema.sql)
into a versioned database migration. The PostgreSQL adapter in `smd-aggregate` stores one JSONB record and a version per aggregate type and ID.
Configure Jackson for all state components, including domain value types.

```java
@Bean
AggregateStateStore states(DataSource dataSource, TransactionProvider transactions, JsonMapper mapper) {
    return new PostgresAggregateStateStore(new SpringConnectionProvider(dataSource), transactions, mapper);
}

@Bean
AggregatesConfigurer aggregates(AggregateStateStore states) {
    return AggregatesConfigurer.stateStored(states);
}
```

Import `AggregateStateStore` and `AggregatesConfigurer` from `app.dodb.smd.aggregate`, `PostgresAggregateStateStore` from
`app.dodb.smd.aggregate.postgres`, and `SpringConnectionProvider` from `app.dodb.smd.spring`.
This configuration works with the event store disabled. To keep event sourcing for other aggregates, enable the event store and replace the second bean.

```java
@Bean
AggregatesConfigurer aggregates(AggregateStateStore states, EventStore events) {
    return spec -> spec
        .aggregate(Ticket.class).stateStored(states)
        .anyAggregate().eventSourced(events);
}
```

A specific class selection wins over `anyAggregate()` in either direction. Choose one store per aggregate. Changing the selection for existing data requires a migration.
For example, replay the stream into state rows before switching and prevent writes during the cutover. Migrate stored JSON when the state schema changes.

## Transactions and events

SMD saves the complete state before publishing the command's events in application order. A synchronous handler can load that state in the same transaction.
Every event retains its message ID and metadata and carries the aggregate subject. Ordinary event routes apply. An enabled event store inlet records these events
without stream versions, so they can feed processing groups and never participate in aggregate replay. Without a durable sink, events have no durable history.

Creation inserts version 1. Each successful write increments the version by one, including commands that apply several events. Commands without events skip the write.
A duplicate creation or stale version raises `ConcurrentAggregateChangeException` before publication. A failing synchronous handler rolls back the state and
transactional sinks using the same transaction. External side effects require their own delivery guarantees.

## Custom storage

Implement `AggregateStateStore` to map a state record to your own columns. Return the transaction provider owning the connection. Implement
`load(subject, stateType)` with an empty result for a missing row or a `StoredState<S>` containing the requested record and a positive version.
For `save(subject, expectedVersion, state)`, insert only when the expected version is zero. Otherwise update only a matching row and version.
Make the version check and write atomic and throw `ConcurrentAggregateChangeException` on a conflict. Make writes visible to later loads in the same transaction.
