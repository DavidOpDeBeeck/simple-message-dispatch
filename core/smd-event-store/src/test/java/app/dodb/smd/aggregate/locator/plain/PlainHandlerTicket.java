package app.dodb.smd.aggregate.locator.plain;

import app.dodb.smd.aggregate.Aggregate;
import app.dodb.smd.aggregate.AggregateEventHandler;
import app.dodb.smd.aggregate.AggregateId;
import app.dodb.smd.aggregate.AggregateState;
import app.dodb.smd.aggregate.AssignTestTicketCommand;
import app.dodb.smd.aggregate.TestTicketOpenedEvent;
import app.dodb.smd.api.command.CommandHandler;

import java.util.UUID;

@Aggregate("plain-handler-ticket")
public class PlainHandlerTicket {

    @CommandHandler
    public static String handle(AssignTestTicketCommand command) {
        return command.assignee();
    }

    @AggregateState
    record State(@AggregateId UUID ticketId) {

        @AggregateEventHandler
        static State on(TestTicketOpenedEvent event) {
            return new State(event.ticketId());
        }
    }
}
