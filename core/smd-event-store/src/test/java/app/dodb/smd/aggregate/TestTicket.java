package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;

import java.util.UUID;

@Aggregate("test-ticket")
public class TestTicket {

    @AggregateCommandHandler
    public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
        return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
    }

    @AggregateCommandHandler
    public static AggregateContext<State, Event> handle(AssignTestTicketCommand command, AggregateContext<State, Event> ticket) {
        var state = ticket.state();
        if (state.status() != TestTicketStatus.OPEN) {
            throw new IllegalStateException("Ticket cannot be assigned in status " + state.status());
        }
        return ticket.apply(new TestTicketAssignedEvent(state.ticketId(), command.assignee()));
    }

    @AggregateCommandHandler
    public static AggregateContext<State, Event> handle(ResolveTestTicketCommand command, AggregateContext<State, Event> ticket) {
        var state = ticket.state();
        if (state.status() != TestTicketStatus.ASSIGNED) {
            throw new IllegalStateException("Ticket cannot be resolved in status " + state.status());
        }
        return ticket.apply(new TestTicketResolvedEvent(state.ticketId(), command.resolution()));
    }

    @AggregateCommandHandler
    public static AggregateContext<State, Event> handle(MisdirectTestTicketCommand command, AggregateContext<State, Event> ticket) {
        return ticket.apply(new TestTicketMisdirectedEvent(command.otherTicketId()));
    }

    @AggregateState
    public record State(@AggregateId UUID ticketId, TestTicketStatus status, String assignee) {

        @AggregateEventHandler
        static State on(TestTicketOpenedEvent event) {
            return new State(event.ticketId(), TestTicketStatus.OPEN, null);
        }

        @AggregateEventHandler
        State on(TestTicketAssignedEvent event) {
            return new State(ticketId, TestTicketStatus.ASSIGNED, event.assignee());
        }

        @AggregateEventHandler
        State on(TestTicketResolvedEvent event) {
            return new State(ticketId, TestTicketStatus.RESOLVED, assignee);
        }

        @AggregateEventHandler
        State on(TestTicketMisdirectedEvent event) {
            return this;
        }
    }
}
