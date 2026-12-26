package app.dodb.smd.aggregate.locator.single;

import app.dodb.smd.aggregate.Aggregate;
import app.dodb.smd.aggregate.AggregateCommandHandler;
import app.dodb.smd.aggregate.AggregateContext;
import app.dodb.smd.aggregate.AggregateCreator;
import app.dodb.smd.aggregate.AggregateEventHandler;
import app.dodb.smd.aggregate.AggregateId;
import app.dodb.smd.aggregate.AggregateState;
import app.dodb.smd.aggregate.AssignTestTicketCommand;
import app.dodb.smd.aggregate.OpenTestTicketCommand;
import app.dodb.smd.aggregate.TestTicketAssignedEvent;
import app.dodb.smd.aggregate.TestTicketOpenedEvent;
import app.dodb.smd.api.event.Event;

import java.util.UUID;

@Aggregate("located-ticket")
public class LocatedTicket {

    @AggregateCommandHandler
    public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
        return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
    }

    @AggregateCommandHandler
    public static AggregateContext<State, Event> handle(AssignTestTicketCommand command, AggregateContext<State, Event> context) {
        context.apply(new TestTicketAssignedEvent(command.ticketId(), command.assignee()));
        return context;
    }

    @AggregateState
    record State(@AggregateId UUID ticketId) {

        @AggregateEventHandler
        static State on(TestTicketOpenedEvent event) {
            return new State(event.ticketId());
        }

        @AggregateEventHandler
        State on(TestTicketAssignedEvent event) {
            return this;
        }
    }
}
