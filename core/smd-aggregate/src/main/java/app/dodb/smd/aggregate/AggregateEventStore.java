package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.TransactionProvider;

import java.util.List;

public interface AggregateEventStore {

    TransactionProvider transactionProvider();

    List<EventMessage<?>> loadSubjectStream(Subject subject);

    void appendAndPublish(Subject subject, long expectedVersion, List<EventMessage<?>> events, EventPublisher publisher);
}
