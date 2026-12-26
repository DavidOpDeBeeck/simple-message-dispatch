package app.dodb.smd.ticket.domain;

import app.dodb.smd.aggregate.AggregateNotFoundException;
import app.dodb.smd.aggregate.AggregateTestFixture;
import app.dodb.smd.ticket.drivingport.command.AssignTicketCommand;
import app.dodb.smd.ticket.drivingport.command.OpenTicketCommand;
import app.dodb.smd.ticket.drivingport.command.ResolveTicketCommand;
import app.dodb.smd.ticket.drivingport.event.TicketAssignedEvent;
import app.dodb.smd.ticket.drivingport.event.TicketOpenedEvent;
import app.dodb.smd.ticket.drivingport.event.TicketResolvedEvent;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static app.dodb.smd.ticket.drivingport.transferobject.TicketStatus.ASSIGNED;
import static app.dodb.smd.ticket.drivingport.transferobject.TicketStatus.OPEN;
import static app.dodb.smd.ticket.drivingport.transferobject.TicketStatus.RESOLVED;
import static app.dodb.smd.ticket.test.TicketTestConstants.TICKET_ASSIGNEE;
import static app.dodb.smd.ticket.test.TicketTestConstants.TICKET_DESCRIPTION;
import static app.dodb.smd.ticket.test.TicketTestConstants.TICKET_RESOLUTION;
import static app.dodb.smd.ticket.test.TicketTestConstants.TICKET_TITLE;
import static org.assertj.core.api.InstanceOfAssertFactories.type;

class TicketTest {

    private static final UUID TICKET_ID = UUID.fromString("3f2b8c1e-6d4a-4f7b-9e21-5c8d0a7b6e13");

    private final AggregateTestFixture<Ticket> fixture = AggregateTestFixture.of(Ticket.class);

    @Test
    void openTicketCommand_noPriorActivity_startsStreamWithOpenedEvent() {
        fixture.givenNoPriorActivity()
            .when(new OpenTicketCommand(TICKET_TITLE, TICKET_DESCRIPTION))
            .expectResultSatisfying(ticketId -> ticketId.isNotNull())
            .expectEventsSatisfying(events -> events.singleElement(type(TicketOpenedEvent.class))
                .returns(TICKET_TITLE, TicketOpenedEvent::title)
                .returns(TICKET_DESCRIPTION, TicketOpenedEvent::description));
    }

    @Test
    void assignTicketCommand_openTicket_appendsAssignedEvent() {
        fixture.given(new TicketOpenedEvent(TICKET_ID, TICKET_TITLE, TICKET_DESCRIPTION))
            .when(new AssignTicketCommand(TICKET_ID, TICKET_ASSIGNEE))
            .expectEvents(new TicketAssignedEvent(TICKET_ID, TICKET_ASSIGNEE))
            .expectState(new Ticket.State(TICKET_ID, ASSIGNED))
            .expectResult(TICKET_ID);
    }

    @Test
    void resolveTicketCommand_assignedTicket_appendsResolvedEvent() {
        fixture.givenState(new Ticket.State(TICKET_ID, OPEN))
            .given(new TicketAssignedEvent(TICKET_ID, TICKET_ASSIGNEE))
            .when(new ResolveTicketCommand(TICKET_ID, TICKET_RESOLUTION))
            .expectEvents(new TicketResolvedEvent(TICKET_ID, TICKET_RESOLUTION))
            .expectState(new Ticket.State(TICKET_ID, RESOLVED))
            .expectResult(TICKET_ID);
    }

    @Test
    void resolveTicketCommand_openTicket_rejectsTransition() {
        fixture.given(new TicketOpenedEvent(TICKET_ID, TICKET_TITLE, TICKET_DESCRIPTION))
            .when(new ResolveTicketCommand(TICKET_ID, TICKET_RESOLUTION))
            .expectException(InvalidTicketTransitionException.class,
                exception -> exception.hasMessageContaining("expectedStatus=ASSIGNED, actualStatus=OPEN"));
    }

    @Test
    void assignTicketCommand_unknownTicket_throwsAggregateNotFound() {
        fixture.givenNoPriorActivity()
            .when(new AssignTicketCommand(TICKET_ID, TICKET_ASSIGNEE))
            .expectException(AggregateNotFoundException.class,
                exception -> exception.hasMessageContaining(TICKET_ID.toString()));
    }
}
