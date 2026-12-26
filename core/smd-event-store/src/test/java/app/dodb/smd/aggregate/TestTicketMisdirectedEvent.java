package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.Event;
import app.dodb.smd.api.event.SubjectId;

import java.util.UUID;

public record TestTicketMisdirectedEvent(@SubjectId("test-ticket") UUID otherTicketId) implements Event {
}
