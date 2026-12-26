package app.dodb.smd.ticket.drivingport.event;

import app.dodb.smd.api.event.Event;

import java.util.UUID;

public sealed interface TicketEvent extends Event
    permits TicketEvent.Creation, TicketEvent.Change {

    UUID ticketId();

    sealed interface Creation extends TicketEvent permits TicketOpenedEvent {
    }

    sealed interface Change extends TicketEvent permits TicketAssignedEvent, TicketResolvedEvent {
    }
}
