package app.dodb.smd.ticket.domain;

import app.dodb.smd.aggregate.Aggregate;
import app.dodb.smd.aggregate.AggregateCommandHandler;
import app.dodb.smd.aggregate.AggregateContext;
import app.dodb.smd.aggregate.AggregateCreator;
import app.dodb.smd.aggregate.AggregateEventHandler;
import app.dodb.smd.aggregate.AggregateId;
import app.dodb.smd.aggregate.AggregateState;
import app.dodb.smd.ticket.drivingport.command.AssignTicketCommand;
import app.dodb.smd.ticket.drivingport.command.OpenTicketCommand;
import app.dodb.smd.ticket.drivingport.command.ResolveTicketCommand;
import app.dodb.smd.ticket.drivingport.event.TicketAssignedEvent;
import app.dodb.smd.ticket.drivingport.event.TicketEvent.Change;
import app.dodb.smd.ticket.drivingport.event.TicketEvent.Creation;
import app.dodb.smd.ticket.drivingport.event.TicketOpenedEvent;
import app.dodb.smd.ticket.drivingport.event.TicketResolvedEvent;
import app.dodb.smd.ticket.drivingport.transferobject.TicketStatus;

import java.util.UUID;

import static app.dodb.smd.ticket.drivingport.transferobject.TicketStatus.ASSIGNED;
import static app.dodb.smd.ticket.drivingport.transferobject.TicketStatus.OPEN;
import static app.dodb.smd.ticket.drivingport.transferobject.TicketStatus.RESOLVED;
import static java.util.Objects.requireNonNull;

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
