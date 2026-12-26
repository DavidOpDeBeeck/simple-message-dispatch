package app.dodb.smd.aggregate;

import java.util.List;

public interface AggregatesConfigurer {

    void configure(AggregatesSpec spec);

    static AggregatesConfigurer multi(List<AggregatesConfigurer> configurers) {
        return spec -> configurers.forEach(configurer -> configurer.configure(spec));
    }

    static AggregatesConfigurer eventSourced(AggregateEventStore store) {
        return spec -> spec.anyAggregate().eventSourced(store);
    }
}
