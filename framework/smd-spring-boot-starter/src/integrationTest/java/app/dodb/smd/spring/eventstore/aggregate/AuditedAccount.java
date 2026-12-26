package app.dodb.smd.spring.eventstore.aggregate;

import app.dodb.smd.aggregate.Aggregate;
import app.dodb.smd.aggregate.AggregateCommandHandler;
import app.dodb.smd.aggregate.AggregateContext;
import app.dodb.smd.aggregate.AggregateCreator;
import app.dodb.smd.aggregate.AggregateEventHandler;
import app.dodb.smd.aggregate.AggregateId;
import app.dodb.smd.aggregate.AggregateState;
import app.dodb.smd.api.event.Event;

import java.util.UUID;

@Aggregate("audited-account")
public class AuditedAccount {

    @AggregateCommandHandler
    public static AggregateContext<State, Event> handle(OpenAuditedAccountCommand command, AuditLog auditLog, AggregateCreator<State, AuditedAccountOpenedEvent, Event> creator) {
        auditLog.record("opened " + command.accountId());
        return creator.create(new AuditedAccountOpenedEvent(command.accountId()));
    }

    @AggregateState
    record State(@AggregateId UUID accountId) {

        @AggregateEventHandler
        static State on(AuditedAccountOpenedEvent event) {
            return new State(event.accountId());
        }
    }
}
