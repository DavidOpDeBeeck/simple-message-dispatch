package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.metadata.principal.Principal;

import java.time.Instant;
import java.util.UUID;

@Aggregate("stamped-test-ticket")
public class StampedTestTicket {

    @AggregateCommandHandler
    public static void handle(OpenTestTicketCommand command, Instant openedAt, Principal openedBy, AggregateCreator<State, Event> creator) {
        creator.create(new TestTicketStampedEvent(command.ticketId(), openedAt, openedBy));
    }

    @AggregateState
    record State(@AggregateId UUID ticketId) {

        @AggregateEventHandler
        static State on(TestTicketStampedEvent event) {
            return new State(event.ticketId());
        }
    }
}
