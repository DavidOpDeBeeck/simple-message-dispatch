package app.dodb.smd.spring;

import app.dodb.smd.aggregate.Aggregates;
import app.dodb.smd.aggregate.AggregatesConfigurer;
import app.dodb.smd.aggregate.PackageBasedAggregateLocator;
import app.dodb.smd.api.command.CommandGateway;
import app.dodb.smd.api.command.CommandHandlerLocator;
import app.dodb.smd.api.command.PackageBasedCommandHandlerLocator;
import app.dodb.smd.api.command.bus.CommandBusInterceptor;
import app.dodb.smd.api.command.bus.CommandBusSpec;
import app.dodb.smd.api.command.bus.TransactionalCommandBusInterceptor;
import app.dodb.smd.api.event.EventPublisher;
import app.dodb.smd.api.event.PackageBasedProcessingGroupLocator;
import app.dodb.smd.api.event.ProcessingGroupInterceptor;
import app.dodb.smd.api.event.ProcessingGroupLocator;
import app.dodb.smd.api.event.bus.EventBusInterceptor;
import app.dodb.smd.api.event.bus.EventBusSpec;
import app.dodb.smd.api.event.bus.ProcessingGroupsConfigurer;
import app.dodb.smd.api.event.bus.TransactionalEventBusInterceptor;
import app.dodb.smd.api.event.delivery.EventRoute;
import app.dodb.smd.api.event.delivery.EventSinkInterceptor;
import app.dodb.smd.api.framework.ObjectCreator;
import app.dodb.smd.api.framework.TransactionProvider;
import app.dodb.smd.api.metadata.MetadataFactory;
import app.dodb.smd.api.metadata.principal.PrincipalProvider;
import app.dodb.smd.api.metadata.principal.SimplePrincipalProvider;
import app.dodb.smd.api.metadata.time.SystemTimeProvider;
import app.dodb.smd.api.metadata.time.TimeProvider;
import app.dodb.smd.api.query.PackageBasedQueryHandlerLocator;
import app.dodb.smd.api.query.QueryGateway;
import app.dodb.smd.api.query.QueryHandlerLocator;
import app.dodb.smd.api.query.bus.QueryBusInterceptor;
import app.dodb.smd.api.query.bus.QueryBusSpec;
import app.dodb.smd.api.query.bus.TransactionalQueryBusInterceptor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

import java.util.List;

import static app.dodb.smd.api.event.bus.ProcessingGroupsConfigurer.defaultSynchronous;
import static app.dodb.smd.api.event.bus.ProcessingGroupsConfigurer.multi;
import static org.springframework.core.Ordered.HIGHEST_PRECEDENCE;

@AutoConfiguration
public class SMDAutoConfiguration {

    public static final int TRACING_INTERCEPTOR_ORDER = HIGHEST_PRECEDENCE;
    public static final int TRANSACTION_INTERCEPTOR_ORDER = TRACING_INTERCEPTOR_ORDER + 1;

    @Bean
    @ConditionalOnMissingBean
    public ObjectCreator objectCreator(ApplicationContext applicationContext) {
        return new SpringObjectCreator(applicationContext);
    }

    @Bean
    @ConditionalOnMissingBean
    public PrincipalProvider principalProvider() {
        return new SimplePrincipalProvider();
    }

    @Bean
    @ConditionalOnMissingBean
    public TimeProvider timeProvider() {
        return new SystemTimeProvider();
    }

    @Bean
    @ConditionalOnMissingBean
    public TransactionProvider transactionProvider() {
        return new SpringTransactionProvider();
    }

    @Bean
    public CommandHandlerLocator commandHandlerLocator(List<SMDProperties> properties, ObjectCreator objectCreator) {
        List<String> packages = combinePackages(properties);
        return new PackageBasedCommandHandlerLocator(packages, objectCreator);
    }

    @Bean
    @ConditionalOnMissingBean
    public Aggregates aggregates(List<AggregatesConfigurer> configurers, EventPublisher publisher, PrincipalProvider principal, TimeProvider time) {
        return new Aggregates(AggregatesConfigurer.multi(configurers), publisher, new MetadataFactory(principal, time));
    }

    @Bean
    public CommandHandlerLocator aggregateCommandHandlerLocator(List<SMDProperties> properties, Aggregates aggregates, ObjectCreator objectCreator) {
        return new PackageBasedAggregateLocator(combinePackages(properties), aggregates, objectCreator);
    }

    @Bean
    public ProcessingGroupLocator processingGroupLocator(List<SMDProperties> properties, ObjectCreator objectCreator) {
        List<String> packages = combinePackages(properties);
        return new PackageBasedProcessingGroupLocator(packages, objectCreator);
    }

    @Bean
    public QueryHandlerLocator queryHandlerLocator(List<SMDProperties> properties, ObjectCreator objectCreator) {
        List<String> packages = combinePackages(properties);
        return new PackageBasedQueryHandlerLocator(packages, objectCreator);
    }

    @Bean
    @ConditionalOnMissingBean
    public ProcessingGroupsConfigurer processingGroupsConfigurer() {
        return defaultSynchronous();
    }

    @Bean
    @Order(TRANSACTION_INTERCEPTOR_ORDER)
    public CommandBusInterceptor transactionalCommandBusInterceptor(TransactionProvider transactionProvider) {
        return new TransactionalCommandBusInterceptor(transactionProvider);
    }

    @Bean
    @Order(TRANSACTION_INTERCEPTOR_ORDER)
    public EventBusInterceptor transactionalEventBusInterceptor(TransactionProvider transactionProvider) {
        return new TransactionalEventBusInterceptor(transactionProvider);
    }

    @Bean
    @Order(TRANSACTION_INTERCEPTOR_ORDER)
    public QueryBusInterceptor transactionalQueryBusInterceptor(TransactionProvider transactionProvider) {
        return new TransactionalQueryBusInterceptor(transactionProvider);
    }

    @Bean
    @ConditionalOnMissingBean
    public CommandGateway commandGateway(TimeProvider timeProvider,
                                         PrincipalProvider principalProvider,
                                         List<CommandHandlerLocator> locators,
                                         List<CommandBusInterceptor> interceptors,
                                         List<CommandBusSpecCustomizer> customizers) {
        var spec = CommandBusSpec.withoutDefaults()
            .time(timeProvider)
            .principal(principalProvider)
            .commandHandlers(CommandHandlerLocator.combine(locators))
            .interceptors(interceptors);
        customizers.forEach(customizer -> customizer.customize(spec));
        return spec.create();
    }

    @Bean
    @ConditionalOnMissingBean
    public EventPublisher eventPublisher(TimeProvider timeProvider,
                                         PrincipalProvider principalProvider,
                                         List<ProcessingGroupLocator> locators,
                                         List<ProcessingGroupsConfigurer> processingGroupsConfigurers,
                                         List<EventBusInterceptor> interceptors,
                                         List<EventSinkInterceptor> sinkInterceptors,
                                         List<ProcessingGroupInterceptor> processingGroupInterceptors,
                                         List<EventRoute> routes,
                                         List<EventBusSpecCustomizer> customizers) {
        var spec = EventBusSpec.withoutDefaults()
            .time(timeProvider)
            .principal(principalProvider)
            .processingGroups(ProcessingGroupLocator.combine(locators), multi(processingGroupsConfigurers))
            .interceptors(interceptors)
            .sinkInterceptors(sinkInterceptors)
            .processingGroupInterceptors(processingGroupInterceptors)
            .routes(routes);
        customizers.forEach(customizer -> customizer.customize(spec));
        return spec.create();
    }

    @Bean
    @ConditionalOnMissingBean
    public QueryGateway queryGateway(TimeProvider timeProvider,
                                     PrincipalProvider principalProvider,
                                     List<QueryHandlerLocator> locators,
                                     List<QueryBusInterceptor> interceptors,
                                     List<QueryBusSpecCustomizer> customizers) {
        var spec = QueryBusSpec.withoutDefaults()
            .time(timeProvider)
            .principal(principalProvider)
            .queryHandlers(QueryHandlerLocator.combine(locators))
            .interceptors(interceptors);
        customizers.forEach(customizer -> customizer.customize(spec));
        return spec.create();
    }

    private static List<String> combinePackages(List<SMDProperties> properties) {
        return properties.stream()
            .map(SMDProperties::packages)
            .flatMap(List::stream)
            .toList();
    }
}
