# SMD: Messages and Event-Sourced Aggregates

## Contents

- [6. Messages](#6-messages)
- [7. Event-Sourced Aggregates](#7-event-sourced-aggregates)

## 6. Messages

```java
public record OpenTicketCommand(String title, String description) implements Command<UUID> {

    public OpenTicketCommand {
        title = Require.text(title, "title", "OpenTicketCommand");
        description = Require.text(description, "description", "OpenTicketCommand");
    }
}
```

```java
public record AssignTicketCommand(@TargetAggregateId UUID ticketId, String assignee) implements Command<UUID> {

    public AssignTicketCommand {
        requireNonNull(ticketId);
        assignee = Require.text(assignee, "assignee", "AssignTicketCommand");
    }
}
```

```java
public record GetTicketQuery(UUID ticketId) implements Query<Optional<TicketDTO>> {

    public GetTicketQuery {
        requireNonNull(ticketId);
    }
}
```

```java
public sealed interface TicketEvent extends Event permits TicketOpenedEvent, TicketAssignedEvent, TicketResolvedEvent {

    UUID ticketId();
}
```

```java
public record TicketOpenedEvent(@SubjectId("ticket") UUID ticketId, String title, String description) implements TicketEvent {

    public TicketOpenedEvent {
        requireNonNull(ticketId);
        requireNonNull(title);
        requireNonNull(description);
    }
}
```

- `Require.text` is a small helper of your own in `drivingport` that rejects blank strings with a message naming the field and the message type.
- A sealed interface per subject lets one handler take every event of that subject, such as `on(TicketEvent event)`. Event handlers also receive subtypes of their
  parameter type.
- `@SubjectId("<type>")` on the ID gives the event a subject: durable media keep the events of one subject in order. Use the aggregate's `@Aggregate` name as the type
  for events about that aggregate. Aggregates set the subject themselves, but declaring it keeps the subject when the event is published outside the aggregate, for example
  in a test. A declared subject that differs from the aggregate fails publication.
- Use stable domain values for subject IDs. On the event store, the events without a subject share one sequence per group, so one failing subjectless event holds
  back every other subjectless event of that group. Give events a subject whenever they are about something.

## 7. Event-Sourced Aggregates

An `@Aggregate` groups public static command handlers. SMD never constructs the aggregate. Its nested `@AggregateState` record holds the current state.
The record's event handlers return the next state both during command handling and replay. Import the aggregate API from `app.dodb.smd.aggregate`.

```java
@Aggregate("ticket")
public class Ticket {

    @AggregateCommandHandler
    public static void handle(OpenTicketCommand command, AggregateCreator<State, TicketEvent> creator) {
        creator.create(new TicketOpenedEvent(UUID.randomUUID(), command.title(), command.description()));
    }

    @AggregateCommandHandler
    public static UUID handle(AssignTicketCommand command, AggregateContext<State, TicketEvent> ticket) {
        var state = ticket.state();
        state.requireStatus(OPEN, "assign");
        return ticket.apply(new TicketAssignedEvent(state.ticketId(), command.assignee())).ticketId();
    }

    @AggregateCommandHandler
    public static UUID handle(ResolveTicketCommand command, AggregateContext<State, TicketEvent> ticket) {
        var state = ticket.state();
        state.requireStatus(ASSIGNED, "resolve");
        return ticket.apply(new TicketResolvedEvent(state.ticketId(), command.resolution())).ticketId();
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
- Each `@AggregateCommandHandler` takes exactly one of `AggregateCreator` or `AggregateContext`. SMD checks this pairing with the command during discovery.
- For creation, use a `void` handler with `AggregateCreator<State, TicketEvent>`. The command implements `Command<UUID>` for a UUID ID and omits `@TargetAggregateId`.
  Call `creator.create(event)` exactly once. It applies the first event and returns an `AggregateContext` for any further decisions and events.
  The command bus returns the resulting state's `@AggregateId`.
- For updates, take `AggregateContext<State, TicketEvent>`. The command must declare one `@TargetAggregateId` with the same type as the ID.
  SMD loads the state before invoking the handler. An unknown ID fails with `AggregateNotFoundException`.
- Both objects belong to one command on the handler thread. Each `apply(event)` immediately returns the new state. Call `state()` on the context to read the latest state.
  An earlier record still represents the earlier state. Keep its components immutable, including nested collections.
- Create state with a static `@AggregateEventHandler`. All later transitions use instance methods and must preserve the ID. Every event needs a handler.
  Return `this` for an event that leaves state unchanged. SMD checks concrete members of sealed event families declared on either parameter during discovery.
  Other events are checked when applied. Keep transitions deterministic and free of side effects because replay invokes them again.
- Use `@AggregateCommandHandler` for decisions. A handler can take metadata and collaborators as additional parameters. A collaborator can supply facts for a decision.
  Capture those facts in the events so replay does not query collaborators.
- A thrown command exception appends nothing. A synchronous follow-up command sees the whole batch of pending events in the same transaction.
  A concurrent write fails with `ConcurrentAggregateChangeException` and rolls back. SMD does not retry it.
- A retried creation can take a stable ID from the command. A duplicate creation conflicts at commit. A durable policy should check whether its work already happened.
- The Spring Boot starter uses the single enabled event store by default. To choose stores, provide an `AggregatesConfigurer` bean.
  Use `spec.aggregate(Ticket.class).eventSourced(ticketStore).anyAggregate().eventSourced(otherStore)`. Each discovered aggregate needs a selection or fallback.
- Prefer sending a command. For direct operations use `aggregates.repository(Ticket.class, Ticket.State.class)` on the `Aggregates` bean.

### State storage

Keep the same handlers and fixture. For PostgreSQL, apply `db/smd/aggregate-state-schema.sql` from `smd-aggregate` and configure Jackson 3 for the state record.
Use `new PostgresAggregateStateStore(new SpringConnectionProvider(dataSource), transactions, mapper)` from `app.dodb.smd.aggregate.postgres`.
Register `AggregatesConfigurer.stateStored(states)` for all aggregates, or mix stores with
`spec.aggregate(Ticket.class).stateStored(states).anyAggregate().eventSourced(events)`.
The latest record is authoritative. Migrate its JSON when its shape changes. Switching persistence for existing aggregates needs a data migration.

Each command that applies events writes one version before publication. A stale write fails with `ConcurrentAggregateChangeException`.
Synchronous handlers see the saved record. Use a shared transaction for state and sinks. The events carry the subject and follow normal routes.
An enabled event store inlet keeps them without stream versions. State storage alone works with the event store disabled.
