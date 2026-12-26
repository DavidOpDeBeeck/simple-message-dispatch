package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;

import java.util.UUID;

@Aggregate("formatted-test-ticket")
public class FormattedTestTicket {

    @AggregateCommandHandler
    public static void handle(OpenTestTicketCommand command, TitleFormatter formatter, AggregateCreator<State, Event> creator) {
        creator.create(new TestTicketOpenedEvent(command.ticketId(), formatter.format(command.title())));
    }

    @AggregateState
    record State(@AggregateId UUID ticketId) {

        @AggregateEventHandler
        static State on(TestTicketOpenedEvent event) {
            return new State(event.ticketId());
        }
    }
}
