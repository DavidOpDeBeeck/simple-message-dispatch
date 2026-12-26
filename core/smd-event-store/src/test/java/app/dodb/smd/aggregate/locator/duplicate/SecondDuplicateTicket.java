package app.dodb.smd.aggregate.locator.duplicate;

import app.dodb.smd.aggregate.Aggregate;
import app.dodb.smd.aggregate.AggregateCommandHandler;
import app.dodb.smd.aggregate.AggregateContext;
import app.dodb.smd.aggregate.AggregateCreator;
import app.dodb.smd.aggregate.AggregateEventHandler;
import app.dodb.smd.aggregate.AggregateId;
import app.dodb.smd.aggregate.AggregateState;
import app.dodb.smd.aggregate.OpenTestTicketCommand;
import app.dodb.smd.aggregate.TestTicketOpenedEvent;
import app.dodb.smd.api.event.Event;

import java.util.UUID;

@Aggregate("duplicate-ticket")
public class SecondDuplicateTicket {

    @AggregateCommandHandler
    public static AggregateContext<State, Event> handle(OpenTestTicketCommand command, AggregateCreator<State, TestTicketOpenedEvent, Event> creator) {
        return creator.create(new TestTicketOpenedEvent(command.ticketId(), command.title()));
    }

    @AggregateState
    record State(@AggregateId UUID ticketId) {

        @AggregateEventHandler
        static State on(TestTicketOpenedEvent event) {
            return new State(event.ticketId());
        }
    }
}
