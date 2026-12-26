# Event Sourcing

`smd-event-store` keeps events in PostgreSQL 15+ as the record of what happened. [Aggregates](#event-sourced-aggregates) rebuild their state from their own events, and
processing groups build projections from the same events. The module is included in the Spring Boot starter.

An `EventStore` is an `EventMedium`: its inlet stores ordinary events in the publisher's transaction, and its outlet polls the store and delivers the events to each
subscribed processing group. Unlike a [durable event dispatcher](durable-delivery.md), the store keeps every event, so a new processing group starts at the first one.

## Guarantees

| Concern      | Behavior                                                                                               |
|--------------|--------------------------------------------------------------------------------------------------------|
| Storing      | An event is stored only if the publisher's transaction commits; a failure to store fails the publisher |
| Aggregates   | A command's events are appended with consecutive versions; a concurrent change fails and rolls back    |
| Delivery     | At least once per processing group                                                                     |
| Order        | Per [subject](#identify-event-subjects), in the order the events were stored                           |
| Failures     | Retried with backoff, then abandoned after `max-retries`; only the failing subject waits               |
| Transactions | A processing group's handlers and its progress commit together                                         |

Handlers must still be idempotent: a crash or a later failure in the same batch can deliver an event again.

## Spring Boot Setup

The Spring Boot starter already includes the event-sourcing module. Your application still needs:

- a configured `DataSource`
- a PostgreSQL JDBC driver
- the SMD schema applied before polling starts

With Spring Boot dependency management, add JDBC, Flyway, and the PostgreSQL driver without versions:

```kotlin
dependencies {
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
}
```

Copy [event-store-schema.sql](../core/smd-event-store/src/main/resources/db/smd/event-store-schema.sql) into a versioned application migration such as
`src/main/resources/db/migration/V1__smd_event_store.sql`. The event-store schema is not applied automatically and must exist before polling starts.

Then enable event sourcing:

```yaml
smd:
  event-store:
    enabled: true
```

The starter creates an `EventStore` bean, registers its inlet with the default event publisher, and registers the aggregate command handlers in the `@EnableSMD` packages.

### Process Stored Events

Connect processing groups to the store's outlet:

```java
@Bean
ProcessingGroupsConfigurer processingGroupsConfigurer(EventStore eventStore) {
    return groups -> {
        groups.processingGroup("ticket-activity").source(eventStore.outlet());
        groups.anyProcessingGroup().sync();
    };
}
```

Publishing stores events inside the publishing transaction. The scheduler polls and delivers them to `ticket-activity` in new transactions.

## Event-Sourced Aggregates

An `@Aggregate` groups public static command handlers. SMD never constructs the aggregate. Its nested `@AggregateState` record holds the current state.
The record's event handlers return the next state both during command handling and replay. Import the aggregate API from `app.dodb.smd.aggregate`.

Separate the events that create a ticket from those that change it. The compiler then prevents passing an assignment to `create` or an opening to `apply`.

```java
public sealed interface TicketEvent extends Event
    permits TicketEvent.Creation, TicketEvent.Change {

    UUID ticketId();

    sealed interface Creation extends TicketEvent permits TicketOpenedEvent {
    }

    sealed interface Change extends TicketEvent permits TicketAssignedEvent, TicketResolvedEvent {
    }
}
```

`TicketOpenedEvent` implements `TicketEvent.Creation`. Both `TicketAssignedEvent` and `TicketResolvedEvent` implement `TicketEvent.Change`.
Import the nested `Creation` and `Change` types in the aggregate.

```java
@Aggregate("ticket")
public class Ticket {

    @AggregateCommandHandler
    public static AggregateContext<State, Change> handle(OpenTicketCommand command, AggregateCreator<State, Creation, Change> creator) {
        return creator.create(new TicketOpenedEvent(UUID.randomUUID(), command.title(), command.description()));
    }

    @AggregateCommandHandler
    public static AggregateContext<State, Change> handle(AssignTicketCommand command, AggregateContext<State, Change> ticket) {
        var state = ticket.state();
        state.requireStatus(OPEN, "assign");
        return ticket.apply(new TicketAssignedEvent(state.ticketId(), command.assignee()));
    }

    @AggregateCommandHandler
    public static AggregateContext<State, Change> handle(ResolveTicketCommand command, AggregateContext<State, Change> ticket) {
        var state = ticket.state();
        state.requireStatus(ASSIGNED, "resolve");
        return ticket.apply(new TicketResolvedEvent(state.ticketId(), command.resolution()));
    }

    @AggregateState
    public record State(@AggregateId UUID ticketId, TicketStatus status) {

        public State {
            requireNonNull(ticketId);
            requireNonNull(status);
        }

        @AggregateEventHandler
        static State on(TicketOpenedEvent event) {
            return new State(event.ticketId(), OPEN);
        }

        @AggregateEventHandler
        State on(TicketAssignedEvent event) {
            return new State(ticketId, ASSIGNED);
        }

        @AggregateEventHandler
        State on(TicketResolvedEvent event) {
            return new State(ticketId, RESOLVED);
        }

        private void requireStatus(TicketStatus expected, String operation) {
            if (status != expected) {
                throw new InvalidTicketTransitionException(ticketId, status, operation, expected);
            }
        }
    }
}
```

- Keep the `@Aggregate` name stable. It identifies the stream together with the value of the single `@AggregateId` record component.
- All aggregate commands implement `Command<ID>`, where `ID` is the aggregate ID type. The bus returns the resulting state's `@AggregateId`, including for updates that apply no events.
- Every handler returns its own live `AggregateContext<State, Change>`. SMD checks the signature during discovery and the returned object's identity before saving.
- Creation takes `AggregateCreator<State, Creation, Change>` and the command omits `@TargetAggregateId`. Call `creator.create(event)` once.
  You can return that context immediately or chain changes, for example `return creator.create(opened).apply(assigned);`.
- Updates take `AggregateContext<State, Change>`. The command declares one `@TargetAggregateId` of the same type as the ID. An unknown ID fails with `AggregateNotFoundException`.
  Return the supplied context unchanged for a no-op.
- Both objects belong to one command on the handler thread. `apply(first, second)` applies events in order and returns the same context as `apply(first).apply(second)`.
  Use `state()` after each decision to read the latest record. Earlier records keep their previous values. Keep nested collections immutable.
- Use concrete event classes or sealed event families for compile-time separation. SMD checks the matching transitions for each known concrete type during discovery.
  Creation starts with a static `@AggregateEventHandler`. All later transitions are instance methods that preserve the ID. Open event hierarchies are also checked when applied.
  Every event needs a handler. Return `this` for unchanged state. Keep transitions deterministic and free of side effects because replay invokes them again.
- Use `@AggregateCommandHandler` for decisions. A handler can take metadata and collaborators as additional parameters. A collaborator can supply facts for a decision.
  Capture those facts in the events so replay does not query collaborators.

Handlers accept the same metadata parameters as ordinary command and event handlers. An event matches handlers of its supertypes as well.
Use `@AggregateEventHandler(order = ...)` to run multiple matching transitions in ascending order. The first transition of a stream must create the state.
Ambiguous handlers with the same order fail discovery.

### Transactions and Concurrency

Each command runs in one transaction. After the handler returns, SMD assigns consecutive versions and stages its complete batch in the selected store before
publishing the first event. A synchronous policy can immediately send a command against the resulting state. The database append is deferred until the end of
the transaction. A handler failure discards the batch. Event bus and sink interceptors run on publication, after the aggregate events have been staged.

A unique index on the aggregate type, ID, and version guards concurrent changes: when another transaction stored the same version first, the command fails with
`ConcurrentAggregateChangeException` and rolls back. SMD does not retry; send the command again.

A command sees the changes made to its aggregate earlier in the same transaction, such as by a `sync()` policy reacting to the creation event or by an earlier command in
a shared transaction. Their events are stored at commit with consecutive versions; a rollback discards them. A transaction started with `doInNewTransaction` does not see
the outer transaction's uncommitted events.

An aggregate's events have the aggregate as their [subject](#identify-event-subjects): its `@Aggregate` name as the type and its ID. Every medium, such as a
[durable event dispatcher](durable-delivery.md), keeps them in order, with no `@SubjectId` needed. An aggregate event that declares a different `@SubjectId` fails publication.

### Register Aggregates

With one enabled event store, Spring Boot automatically uses it for all aggregates. With several stores, choose the owner of each stream explicitly.

```java
@Bean
public AggregatesConfigurer aggregates(EventStore ticketStore, EventStore otherStore) {
    return spec -> spec
        .aggregate(Ticket.class).eventSourced(ticketStore)
        .anyAggregate().eventSourced(otherStore);
}
```

Spring combines configurers in bean order. A class selection always wins over the fallback. Duplicate selections, unknown classes, missing stores and uncovered
aggregates fail startup. With custom configuration, include `anyAggregate()` or list every class. Keep the same store for a stream throughout its lifetime.

The selected store loads and appends the aggregate's stream. The event publisher still delivers each event to listeners. Event store inlets skip the already
staged aggregate publication, even when multiple inlets are registered. For ordinary events Spring registers the single or `@Primary` store. With multiple stores and no primary, register ordinary event sinks explicitly in an `EventBusSpecCustomizer`. Without Spring,
use `.sinks(eventStore.inlet())` to retain ordinary events. Configure processing groups separately with `.source(eventStore.outlet())`.

Without Spring, register the locator with the command bus.

```java
var aggregates = new Aggregates(AggregatesConfigurer.eventSourced(eventStore), eventBus, new MetadataFactory(principalProvider, timeProvider));
var locator = new PackageBasedAggregateLocator(List.of("com.example.ticket"), aggregates, objectCreator);
var commandBus = CommandBusSpec.withDefaults()
    .commandHandlers(locator)
    .create();
```

Direct repository operations join the current transaction and use the same context and transition rules. The `create` callback receives an `AggregateCreator`.
The repository's `create` returns the resulting state record. Its `update` returns the callback result. Read the value you need inside the callback before SMD closes the context.

```java
var tickets = aggregates.repository(Ticket.class, Ticket.State.class);
var created = tickets.<Creation, Change>create(creator -> Ticket.handle(new OpenTicketCommand("Cannot sign in", "Reset mail missing"), creator));
UUID ticketId = created.ticketId();
var assigned = tickets.<Ticket.State, Change>update(ticketId, context ->
    Ticket.handle(new AssignTicketCommand(ticketId, "alice"), context).state());
```

### Snapshots

For a long-lived aggregate, save the current record periodically to reduce replay. Snapshots are opt-in. The stream remains authoritative and keeps every event.
The handlers, event payloads, projection delivery and aggregate fixture stay the same.

For PostgreSQL, copy [snapshot-schema.sql](../core/smd-event-store/src/main/resources/db/smd/snapshot-schema.sql) into a versioned migration.
Use the same database, connection provider and transaction as the event store. Configure Jackson 3 for all components of the state record.
Import `SnapshotStore` and `Snapshots` from `app.dodb.smd.aggregate` and `PostgresSnapshotStore` from `app.dodb.smd.eventstore.storage.postgres`.

```java
@Bean
SnapshotStore snapshots(ConnectionProvider connections, JsonMapper mapper) {
    return new PostgresSnapshotStore(connections, mapper, 1);
}

@Bean
AggregatesConfigurer aggregates(EventStore events, SnapshotStore snapshots) {
    var tickets = Snapshots.in(snapshots).every(100);

    return spec -> spec
        .aggregate(Ticket.class).eventSourced(events, tickets)
        .anyAggregate().eventSourced(events);
}
```

Choose one trigger per policy. The example uses a positive interval and takes a snapshot when a command crosses a multiple of 100 events.
To enable the same policy for all aggregates, pass it to `anyAggregate().eventSourced(...)`.

```java
var periodic = Snapshots.in(snapshots).every(100);
var onResolution = Snapshots.in(snapshots).on(TicketResolvedEvent.class);
var combined = Snapshots.in(snapshots).when(batch ->
    batch.every(100) || batch.on(TicketResolvedEvent.class));
```

`on` matches the specified type or a subtype anywhere in the command's newly applied events. It has no periodic trigger.
`when` accepts a predicate over a `Snapshots.Batch`. Use Java boolean operators to combine conditions. The batch exposes the aggregate
`subject()`, `previousVersion()`, final `version()`, final state record through `state()`, and an immutable list of the newly applied event messages through `events()`.

SMD evaluates the condition once per command with new events, before publication. Keep the predicate free of side effects. An exception aborts the command.
If the predicate matches, SMD saves one snapshot with the final state and last event ID. A command going from version 99 to 102 saves one snapshot at 102
even if it resolves the ticket at 100. An early snapshot at version 75 leaves the next interval boundary at 100.
Commands without events and historical replay skip the predicate.

SMD defers the snapshot write until its events have been appended, inside the command transaction. Failure of either write rolls back both.
The PostgreSQL store keeps the highest version per subject and format revision. This prevents a caller's snapshot from replacing a newer one scheduled by a synchronous reaction.

On load, SMD verifies the last included event ID at the saved version. The PostgreSQL and in-memory event stores fetch that row and the tail, deserialize only
the tail, then include pending events from the current transaction. An empty tail uses the saved state directly. A missing snapshot, missing boundary event or
different event ID triggers a full replay. A mismatched aggregate ID, unreadable state or storage error fails the command.

The last constructor argument is a positive format revision. Increase it when changing the record shape, transition semantics or historical event interpretation.
New revisions start with full replay. The next matching command creates a fresh snapshot. Old revisions can be removed after all readers have switched.
Keep historical event types and upcasters available. Deleting snapshots must always be safe.

Custom `SnapshotStore` implementations must load by subject and requested state type, participate in the event store transaction and ignore older saves.
Custom event stores can override `AggregateEventStore.loadAfter` to avoid full reads. An empty optional means the boundary did not match.
An optional containing an empty list means the snapshot is current. Custom `EventStorage` adapters can implement `loadSubjectStream(subject, afterVersion)`
to read only versions strictly greater than the supplied version. Both interfaces have full-read defaults for existing adapters.

### Test Aggregates

`AggregateTestFixture` from `smd-aggregate-test` tests one aggregate in given-when-then style, without a database or Spring. `smd-spring-boot-starter-test` already exposes it;
otherwise add it:

```kotlin
dependencies {
    testImplementation("app.dodb:smd-aggregate-test:0.0.15-SNAPSHOT")
}
```

```java
class TicketTest {

    private final AggregateTestFixture<Ticket> fixture = AggregateTestFixture.of(Ticket.class);

    @Test
    void assignTicketCommand_openTicket_appendsAssignedEvent() {
        fixture.given(new TicketOpenedEvent(ticketId, "Cannot sign in", "Reset mail missing"))
            .when(new AssignTicketCommand(ticketId, "alice"))
            .expectEvents(new TicketAssignedEvent(ticketId, "alice"))
            .expectResult(ticketId)
            .expectState(new Ticket.State(ticketId, ASSIGNED));
    }

    @Test
    void resolveTicketCommand_openTicket_rejectsTransition() {
        fixture.given(new TicketOpenedEvent(ticketId, "Cannot sign in", "Reset mail missing"))
            .when(new ResolveTicketCommand(ticketId, "Reset mail resent"))
            .expectException(InvalidTicketTransitionException.class);
    }

    @Test
    void openTicketCommand_noPriorActivity_appliesOpenedEvent() {
        fixture.givenNoPriorActivity()
            .when(new OpenTicketCommand("Cannot sign in", "Reset mail missing"))
            .expectEventsSatisfying(events -> events.singleElement(type(TicketOpenedEvent.class))
                .returns("Cannot sign in", TicketOpenedEvent::title));
    }
}
```

The fixture runs the real command handlers and state transitions in memory. Start with a record, a history or no prior activity.
Only events applied by the tested command count towards `expectEvents`.

```java
fixture.givenState(new Ticket.State(ticketId, OPEN))
    .given(new TicketAssignedEvent(ticketId, "alice"))
    .when(new ResolveTicketCommand(ticketId, "Fixed"))
    .expectState(new Ticket.State(ticketId, RESOLVED));
```

| Step                              | Meaning                                                            |
|-----------------------------------|--------------------------------------------------------------------|
| `givenNoPriorActivity()`          | The aggregate does not exist yet                                   |
| `givenState(state)`               | Seed the state once before any other activity                       |
| `given(events...)`                | Apply past events in order, starting at the current state          |
| `givenCommands(commands...)`      | Commands handled before the tested one                             |
| `when(command)`                   | Handles the tested command                                         |
| `expectEvents(events...)`         | The command applied exactly these events, in order                 |
| `expectNoEvents()`                | The command applied no events                                      |
| `expectResult(result)`            | The command returned this result                                   |
| `expectException(type)`           | The command failed with this type; an overload takes assertions    |
| `expectState(state)`              | Compare the resulting state record by value                        |
| `expectStateSatisfying(type, assertions)` | AssertJ assertions on the typed state record               |
| `expect...Satisfying(assertions)` | AssertJ assertions on the events or result, such as a generated ID |

Expectations on events, the result, or the state fail when the command failed. Configure collaborators, time, principal, or a serializer with the builder:

```java
private final AggregateTestFixture<Ticket> fixture = AggregateTestFixture.builder(Ticket.class)
    .collaborator(AssigneeDirectory.class, assignees)
    .time(() -> Instant.parse("2026-10-31T09:00:00Z"))
    .eventSerializer(eventSerializer)
    .build();
```

Pass your application's `EventSerializer` to also test that events survive serialization; by default the fixture keeps them in memory.

## Store Model

Every stored event has a global position, and an event with a subject also stores the subject's type and ID. An aggregate's events also store their version. Handlers keep
working with `EventMessage`s:

| Column            | Meaning                                                 | In SMD messages                        |
|-------------------|---------------------------------------------------------|----------------------------------------|
| `global_position` | Position across all events; processing groups follow it | `smd.globalPosition` delivery metadata |
| `event_id`        | Unique event identity                                   | `EventMessage.messageId()`             |
| `subject_type`    | The `@Aggregate` name or `@SubjectId` type              | `EventMessage.subject()`               |
| `subject_id`      | The aggregate ID or `@SubjectId` value                  | `EventMessage.subject()`               |
| `subject_version` | Position in an aggregate's stream, starting at 1        | Not exposed                            |
| `event_type`      | Resolved event type name                                | The payload class                      |
| `payload`         | Serialized event                                        | `EventMessage.payload()`               |
| `metadata`        | Serialized metadata                                     | `EventMessage.metadata()`              |
| `occurred_at`     | Publication time                                        | `Metadata.timestamp()`                 |

Events without a subject leave the subject columns empty.

## Use Stable Event Type Names

The default `ClassNameEventTypeResolver` stores Java class names. Renaming or moving an event class can then make old events unreadable. Configure stable application-level names before storing
production events:

```java
@Bean
EventTypeResolver eventTypeResolver() {
    return new StaticEventTypeResolver(Map.of(
        "ticket.opened.v1", TicketOpenedEvent.class
    ));
}
```

Map each event class to one type name. Every type name already in the store must stay in the mapping or be [upcast](#evolve-stored-events) to a current one.

Spring Boot builds the default serializer with Jackson 3 and registers `SMDJacksonModule`. Add Jackson 3 `JacksonModule` or `JsonMapperBuilderCustomizer` beans for normal customization, or provide
your own `EventSerializer` bean for full control.

## Evolve Stored Events

Stored events keep the type name and JSON they were written with. To change an event, give it a new versioned type name, map only current names in the resolver, and register an
`EventUpcaster` bean for each older name:

```java
@Bean
EventTypeResolver eventTypeResolver() {
    return new StaticEventTypeResolver(Map.of(
        "ticket.opened.v2", TicketOpenedEvent.class
    ));
}

// Events stored as ticket.created.v1 continue as ticket.opened.v1.
@Bean
EventUpcaster ticketCreatedV1Upcaster() {
    return EventUpcaster.rename("ticket.created.v1", "ticket.opened.v1");
}

// ticket.opened.v2 added a description.
@Bean
EventUpcaster ticketOpenedV1Upcaster() {
    return EventUpcaster.transform("ticket.opened.v1", "ticket.opened.v2", payload -> payload.put("description", ""));
}
```

`transform` receives the stored payload as a Jackson `ObjectNode` and returns the payload of the next type. Upcasters chain by type name, so an event stored as `ticket.created.v1` passes
through both upcasters and is read as a `TicketOpenedEvent`.

Important rules:

- The message ID, subject, and metadata come from the stored row.
- Upcasters run on every read, including retries. Keep them pure, and never change a released upcaster.
- Invalid upcasters fail startup: two upcasters for one type, a cycle, a type that is neither upcast nor mapped, or an upcaster for a mapped type.
- An upcaster that fails or returns `null` fails the delivery, which is retried like any other failure.
- A custom `EventSerializer` bean ignores `EventUpcaster` beans.

## Publication and Subscriptions

An enabled store saves every event sent through Spring's default publisher, even with no durable groups or with polling disabled. The serializer must support every published event type.

With Spring, `eventStore.send(message)` joins an existing transaction or commits before returning when none exists. Within an SMD transaction, storage is deferred and rolls back with the transaction.

Closing a subscription stops its future polls and lets an active delivery finish. Close the store to shut down its scheduler; Spring handles this automatically.

An outlet filter skips nonmatching events and advances past them. Changing the filter later does not replay those events.

## Identify Event Subjects

A subject is what an event is about, identified by a type and an ID. Within each processing group, the events of one subject are handled in order. An aggregate's events
have the aggregate as their subject. Give other events a subject with `@SubjectId`, naming the subject type:

```java
public record InvoiceSentEvent(
        @SubjectId("invoice") UUID invoiceId,
        String recipient) implements Event {
}
```

`@SubjectId` may annotate one zero-argument method or record component. Any non-null value is converted with `toString()`; `null` and `Optional.empty()` mean no subject.

Important rules:

- The type and the ID together are the identity: invoice `42` and shipment `42` are different subjects. Give events about the same thing the same type, and use an
  aggregate's `@Aggregate` name for events about that aggregate.
- Use stable domain values. Do not use array, collection, debug, or object-identity strings.
- Blank subject IDs and invalid or duplicate accessors fail publication.
- Subject types must fit `VARCHAR(255)` and subject IDs `VARCHAR(500)`.
- All events without a subject share one global subjectless sequence per processing group.

## Make Durable Handlers Idempotent

Event-store delivery is at least once. Use the event message ID as an idempotency key when a handler writes a projection or records an external action:

```java
@Component
@ProcessingGroup("ticket-activity")
public class JdbcTicketActivityProjection {

    private final JdbcTemplate jdbc;

    public JdbcTicketActivityProjection(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventHandler
    public void handle(TicketOpenedEvent event, MessageId eventId) {
        jdbc.update("""
                INSERT INTO ticket_activity (event_id, ticket_id, title)
                VALUES (?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """,
            eventId.value(),
            event.ticketId(),
            event.title()
        );
    }
}
```

The `event_id` column must be unique. Keep the idempotency write and the handler's other database changes in the same delivery transaction. The event store already provides durable retry for external
calls: let failures propagate so the event remains unprocessed and is retried. Because delivery is at least once and a network failure can leave the remote outcome unknown, pass the event ID as an
idempotency key when the external API supports it.

## Processing and Failure Behavior

Each processing group has a scan token and independent state for every subject:

- Events for one subject are processed in store order.
- A failing subject enters retry backoff while other subjects in the fetched window may continue.
- `max-retries` counts attempts after the first attempt. With the default `3`, a subject is abandoned after four failed attempts.
- Once abandoned, later events for that subject are skipped; other subjects continue.
- The group token advances only across contiguous positions that are no longer blocked.
- A missing store position pauses the token. After `gap-timeout`, processing skips the missing range and continues.

A fetched batch runs in one transaction. If a later handler fails, the batch rolls back and SMD replays the successful prefix in a smaller transaction. The failing event is retried on a later poll.
Crashes and rollbacks can cause redelivery, so handlers must remain idempotent.

`batch-size` limits the number of stored events inspected per poll. A subject beyond that window waits for a later poll even when an earlier subject is in backoff.

## Configuration

The defaults are suitable for a basic installation:

| Property                               |              Default | Meaning                                 |
|----------------------------------------|---------------------:|-----------------------------------------|
| `scheduling.enabled`                   |               `true` | Start polling for subscribed groups     |
| `scheduling.initial-delay`             |                `10s` | Wait before the first poll              |
| `scheduling.polling-delay`             |                 `5s` | Delay between completed polls           |
| `scheduling.thread-pool-size`          | available processors | Shared scheduler threads                |
| `processing.max-retries`               |                  `3` | Retries after the initial failure       |
| `processing.batch-size`                |                `100` | Maximum events scanned per poll         |
| `processing.gap-timeout`               |                 `5m` | Wait before skipping a missing position |
| `processing.retry-backoff.strategy`    |        `EXPONENTIAL` | Backoff calculation                     |
| `processing.retry-backoff.base-delay`  |                 `1s` | Initial exponential or linear delay     |
| `processing.retry-backoff.multiplier`  |                `5.0` | Exponential growth factor               |
| `processing.retry-backoff.fixed-delay` |                 `1s` | Fixed-strategy delay                    |
| `processing.retry-backoff.increment`   |                 `5s` | Linear increase per retry               |
| `processing.retry-backoff.max-delay`   |                 `5m` | Exponential or linear delay cap         |

All properties live below `smd.event-store`. A complete exponential example is:

```yaml
smd:
  event-store:
    enabled: true
    scheduling:
      enabled: true
      initial-delay: 10s
      polling-delay: 5s
      thread-pool-size: 1
    processing:
      max-retries: 3
      batch-size: 100
      gap-timeout: 5m
      retry-backoff:
        strategy: EXPONENTIAL
        base-delay: 1s
        multiplier: 5.0
        max-delay: 5m
```

To use another strategy, replace the `processing.retry-backoff` mapping with one of these:

```yaml
# Wait the same amount after every failure.
retry-backoff:
  strategy: FIXED
  fixed-delay: 30s
```

```yaml
# Add increment to the delay after every failure, capped by max-delay.
retry-backoff:
  strategy: LINEAR
  base-delay: 1s
  increment: 5s
  max-delay: 1m
```

Durations and retry counts must be non-negative. Polling delay, batch size, scheduler size, and exponential multiplier must be greater than zero. Invalid configuration fails during application
startup.

## Delivery Metadata

Before each delivery attempt, SMD adds these reserved transient properties to the event metadata:

| Property             | Constant                             | Value                                     |
|----------------------|--------------------------------------|-------------------------------------------|
| `smd.processingId`   | `ProcessingMetadata.PROCESSING_ID`   | New UUID for this attempt                 |
| `smd.globalPosition` | `EventStoreMetadata.GLOBAL_POSITION` | The event's `global_position`             |
| `smd.errorCount`     | `ProcessingMetadata.ERROR_COUNT`     | Failures already recorded for the subject |

Handlers can read them with `@MetadataValue(ProcessingMetadata.ERROR_COUNT)` or `metadata.property(...)`. They describe one delivery, so the messages a handler sends do not
inherit them, and a route that forwards the event to another medium does not carry them along (see [Inherited Properties](core-api.md#inherited-properties)). When a
stored property has the same name, `property(...)` returns the transient value; the metadata stored in `smd_event_store` is never modified.

## Inspect Processing State

The stores expose point-in-time, non-locking diagnostic snapshots:

```java
var token = tokenStore.tokenState("ticket-activity");
var global = eventSequenceStore.eventSequenceState("ticket-activity", new EventSequenceId.Global());
var ticket = eventSequenceStore.eventSequenceState("ticket-activity", new EventSequenceId.OfSubject(new Subject("ticket", ticketId.toString())));
```

`TokenState` reports contiguous progress and any active gap. `EventSequenceState` reports status, progress, failure count, and the latest error for one sequence: the global
sequence of events without a subject, or one subject. Missing state is returned as `Optional.empty()`. SMD does not publish metrics or an HTTP endpoint; adapt these snapshots to your monitoring system
if needed.

## Framework-Agnostic Setup

Without Spring Boot, add the module directly:

```kotlin
dependencies {
    implementation("app.dodb:smd-event-store:0.0.15-SNAPSHOT")
    implementation("tools.jackson.core:jackson-databind:3.0.4")
    runtimeOnly("org.postgresql:postgresql:42.7.10")
}
```

`EventStore` lives in `app.dodb.smd.eventstore`, aggregates in `app.dodb.smd.aggregate`, and the PostgreSQL implementations in `storage.postgres`. Serializers come
from `smd-serialization` (`app.dodb.smd.serialization`), which `smd-event-store` exposes. Supply a `ConnectionProvider` and a `TransactionProvider`, then construct the store:

```java
var mapper = JsonMapper.builder()
    .addModule(new SMDJacksonModule())
    .build();

var eventTypeResolver = new StaticEventTypeResolver(Map.of(
    "ticket.opened.v1", TicketOpenedEvent.class
));

var eventStoreConfig = EventStoreConfig.withDefaults()
    .transactionProvider(transactionProvider)
    .eventStorage(new PostgresEventStorage(connectionProvider))
    .tokenStore(new PostgresTokenStore(connectionProvider))
    .eventSequenceStore(new PostgresEventSequenceStore(connectionProvider))
    .eventSerializer(new JacksonEventSerializer(mapper, eventTypeResolver, List.of()))
    .build();

var eventStore = new EventStore(eventStoreConfig);

var eventBus = EventBusSpec.withDefaults()
    .interceptors(new TransactionalEventBusInterceptor(transactionProvider))
    .sinks(eventStore.inlet())
    .processingGroups(locator, groups -> groups.anyProcessingGroup().source(eventStore.outlet()))
    .create();
```

Pass any `EventUpcaster`s as the serializer's last argument.

`EventStore` implements `EventMedium`: its inlet stores events through the transaction provider, and its outlet polls them. Use `.medium(eventStore)` to register both together.

Close `EventStore` during application shutdown so its scheduler terminates cleanly. Implement `EventStorage`, `TokenStore`, and `EventSequenceStore` plus an equivalent schema to support
another database.

## Schema

Installations need all three tables from the bundled schema:

- `smd_event_store`
- `smd_token_store`
- `smd_event_sequence_state`

The schema uses PostgreSQL `UNIQUE NULLS NOT DISTINCT`, which requires PostgreSQL 15 or newer. It is not applied automatically. Copy it into a versioned Flyway migration or include it through
Liquibase `sqlFile`.

The schema changed incompatibly after 0.0.12, and SMD provides no upgrade script.
