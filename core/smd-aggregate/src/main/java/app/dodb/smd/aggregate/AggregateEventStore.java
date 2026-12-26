package app.dodb.smd.aggregate;

import app.dodb.smd.api.event.EventMessage;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.Subject;
import app.dodb.smd.api.framework.TransactionProvider;
import app.dodb.smd.api.message.MessageId;

import java.util.List;
import java.util.Optional;

public interface AggregateEventStore {

    TransactionProvider transactionProvider();

    List<EventMessage<?>> loadSubjectStream(Subject subject);

    default Optional<List<EventMessage<?>>> loadAfter(Subject subject, long version, MessageId lastEventId) {
        var stream = loadSubjectStream(subject);
        if (version < 1 || version > stream.size() || !stream.get((int) version - 1).messageId().equals(lastEventId)) {
            return Optional.empty();
        }
        return Optional.of(stream.subList((int) version, stream.size()));
    }

    void appendAndPublish(Subject subject, long expectedVersion, List<EventMessage<?>> events, EventPublisher publisher);
}
