package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;

import java.util.UUID;

@Aggregate("test-ticket")
public class TestTicket {

    @AggregateCommandHandler
    public static void handle(OpenTestTicketCommand command, AggregateCreator<State, Event> creator) {
        creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
    }

    @AggregateCommandHandler
    public static String handle(AssignTestTicketCommand command, AggregateContext<State, Event> ticket) {
        var state = ticket.state();
        if (state.status() != TestTicketStatus.OPEN) {
            throw new IllegalStateException("Ticket cannot be assigned in status " + state.status());
        }
        ticket.apply(new TestTicketAssignedEvent(state.ticketId(), command.assignee()));
        return ticket.state().assignee();
    }

    @AggregateCommandHandler
    public static UUID handle(ResolveTestTicketCommand command, AggregateContext<State, Event> ticket) {
        var state = ticket.state();
        if (state.status() != TestTicketStatus.ASSIGNED) {
            throw new IllegalStateException("Ticket cannot be resolved in status " + state.status());
        }
        return ticket.apply(new TestTicketResolvedEvent(state.ticketId(), command.resolution())).ticketId();
    }

    @AggregateCommandHandler
    public static UUID handle(MisdirectTestTicketCommand command, AggregateContext<State, Event> ticket) {
        return ticket.apply(new TestTicketMisdirectedEvent(command.otherTicketId())).ticketId();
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
