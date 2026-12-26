package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;

import java.util.UUID;

public record TestTicketOpenedEvent(UUID ticketId, String title) implements Event {
}
