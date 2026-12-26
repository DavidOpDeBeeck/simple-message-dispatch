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

@Aggregate("bank-account")
public class BankAccount {

    @AggregateCommandHandler
    public static void handle(OpenBankAccountCommand command, AggregateCreator<State, Event> creator) {
        creator.create(new BankAccountOpenedEvent(command.accountId()));
    }

    @AggregateCommandHandler
    public static long handle(DepositMoneyCommand command, DepositLimit limit, AggregateContext<State, Event> account) {
        if (command.amount() <= 0) {
            throw new IllegalArgumentException("Deposit must be positive: " + command.amount());
        }
        if (command.amount() > limit.maximum()) {
            throw new IllegalArgumentException("Deposit exceeds limit of %d: %d".formatted(limit.maximum(), command.amount()));
        }
        return account.apply(new MoneyDepositedEvent(account.state().accountId(), command.amount())).balance();
    }

    @AggregateState
    public record State(@AggregateId UUID accountId, long balance) {

        @AggregateEventHandler
        static State on(BankAccountOpenedEvent event) {
            return new State(event.accountId(), 0);
        }

        @AggregateEventHandler
        State on(MoneyDepositedEvent event) {
            return new State(accountId, balance + event.amount());
        }
    }
}
