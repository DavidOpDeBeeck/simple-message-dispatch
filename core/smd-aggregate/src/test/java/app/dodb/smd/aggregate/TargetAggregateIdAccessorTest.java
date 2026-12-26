package app.dodb.smd.aggregate;

import app.dodb.smd.api.command.Command;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TargetAggregateIdAccessorTest {

    @Test
    void find_componentWithExplicitAccessor_resolvesTarget() {
        var command = new Assign("ticket");

        var target = TargetAggregateIdAccessor.find(Assign.class);

        assertThat(target.orElseThrow().resolve(command)).isEqualTo("ticket");
    }

    @Test
    void find_nonPublicTarget_failsInsteadOfTreatingCommandAsCreation() {
        assertThatThrownBy(() -> TargetAggregateIdAccessor.find(HiddenTarget.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("public, non-static, zero-argument @TargetAggregateId")
            .hasMessageContaining(HiddenTarget.class.getName() + "#target");
    }

    @Test
    void find_multipleTargets_reportsBothAccessors() {
        assertThatThrownBy(() -> TargetAggregateIdAccessor.find(MultipleTargets.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(MultipleTargets.class.getName() + "#first")
            .hasMessageContaining(MultipleTargets.class.getName() + "#second");
    }

    record Assign(@TargetAggregateId String id) implements Command<String> {

        @Override
        public String id() {
            return id;
        }
    }

    record HiddenTarget(String id) implements Command<String> {

        @TargetAggregateId
        private String target() {
            return id;
        }
    }

    record MultipleTargets(@TargetAggregateId String first, @TargetAggregateId String second) implements Command<String> {
    }
}
