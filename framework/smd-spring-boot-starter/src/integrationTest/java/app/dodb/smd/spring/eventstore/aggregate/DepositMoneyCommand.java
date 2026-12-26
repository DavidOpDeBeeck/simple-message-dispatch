package app.dodb.smd.spring.eventstore.aggregate;

import app.dodb.smd.aggregate.TargetAggregateId;
import app.dodb.smd.api.command.Command;

import java.util.UUID;

public record DepositMoneyCommand(@TargetAggregateId UUID accountId, long amount) implements Command<Long> {
}
