package io.github.sunjirapath.dak.probe;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

class ProbeInitializerTest {
    @Test
    void conditionMessagesAreSanitizedByDefault(@TempDir Path dir) throws Exception {
        String json = capture(dir, null);
        assertFalse(json.contains("secret-token-123"), json);
        assertTrue(json.contains("SecretCondition: condition message omitted"), json);
        assertTrue(json.contains("\"matched\":false"), json);
    }

    @Test
    void rawConditionMessagesRequireExplicitOptIn(@TempDir Path dir) throws Exception {
        assertTrue(capture(dir, "true").contains("secret-token-123"));
    }

    private static String capture(Path dir, String includeMessages) throws Exception {
        return capture(dir, includeMessages, context -> {});
    }

    private static String capture(Path dir, String includeMessages, Consumer<GenericApplicationContext> beans) throws Exception {
        String enabled = System.getProperty("dak.enabled");
        String output = System.getProperty("dak.outputDirectory");
        String messages = System.getProperty("dak.includeConditionMessages");
        try {
            System.setProperty("dak.enabled", "true");
            System.setProperty("dak.outputDirectory", dir.toString());
            restore("dak.includeConditionMessages", includeMessages);
            try (GenericApplicationContext context = new GenericApplicationContext()) {
                beans.accept(context);
                ConditionEvaluationReport.get(context.getBeanFactory()).recordConditionEvaluation(
                        "demo.SecretAutoConfiguration", new SecretCondition(),
                        ConditionOutcome.noMatch("credential=secret-token-123"));
                new ProbeInitializer().initialize(context);
                context.refresh();
            }
            try (var files = Files.list(dir)) {
                return Files.readString(files.filter(p -> p.getFileName().toString().startsWith("context-"))
                        .findFirst().orElseThrow());
            }
        } finally {
            restore("dak.enabled", enabled);
            restore("dak.outputDirectory", output);
            restore("dak.includeConditionMessages", messages);
        }
    }

    private static void restore(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }

    static class SecretCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return false;
        }
    }

    @Test
    void runnersAndListenersAreMarkedButFrameworkAndLifecycleBeansAreNot(@TempDir Path dir) throws Exception {
        String json = capture(dir, null, context -> {
            context.registerBean("runner", InheritedRunner.class);
            context.registerBean("applicationRunner", StartupRunner.class);
            context.registerBean("listener", StartupListener.class);
            context.registerBean("lifecycle", ConnectionLifecycle.class);
            context.registerBean("frameworkListener", org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor.class);
        });
        for (String name : new String[]{"runner", "applicationRunner", "listener"}) {
            assertTrue(beanJson(json, name).contains("\"sideEffect\":true"), json);
        }
        for (String name : new String[]{"lifecycle", "frameworkListener"}) {
            assertFalse(beanJson(json, name).contains("\"sideEffect\""), json);
        }
    }

    @Test
    void migrationBeansAreMarkedAndLinkedToEveryDataSource(@TempDir Path dir) throws Exception {
        String json = capture(dir, null, context -> {
            context.registerBean("dataSource", StubDataSource.class);
            var lazy = new org.springframework.beans.factory.support.RootBeanDefinition(StubDataSource.class);
            lazy.setLazyInit(true);
            context.registerBeanDefinition("lazyDataSource", lazy);
            // Spring already records the depends-on edge: it must not be listed twice
            context.registerBean("flyway", org.flywaydb.core.Flyway.class, bd -> bd.setDependsOn("dataSource"));
            context.registerBean("liquibase", liquibase.integration.spring.SpringLiquibase.class);
            context.registerBean("closingLiquibase", org.springframework.dakfixture.ClosingSpringLiquibase.class);
            context.registerBean("service", Object.class);
        });
        for (String name : new String[]{"flyway", "liquibase", "closingLiquibase"}) {
            String bean = beanJson(json, name);
            assertTrue(bean.contains("\"migration\":true"), bean);
            assertTrue(bean.contains("\"dependencies\":[\"dataSource\",\"lazyDataSource\"]"), bean);
            assertFalse(bean.contains("\"sideEffect\""), bean);
        }
        for (String name : new String[]{"dataSource", "lazyDataSource", "service"}) {
            String bean = beanJson(json, name);
            assertFalse(bean.contains("\"migration\""), bean);
            assertTrue(bean.contains("\"dependencies\":[]"), bean);
        }
    }

    @Test
    void migrationCaptureDoesNotInstantiateLazyDataSources(@TempDir Path dir) throws Exception {
        String enabled = System.getProperty("dak.enabled");
        String output = System.getProperty("dak.outputDirectory");
        try {
            System.setProperty("dak.enabled", "true");
            System.setProperty("dak.outputDirectory", dir.toString());
            try (GenericApplicationContext context = new GenericApplicationContext()) {
                var lazy = new org.springframework.beans.factory.support.RootBeanDefinition(StubDataSource.class);
                lazy.setLazyInit(true);
                context.registerBeanDefinition("lazyDataSource", lazy);
                context.registerBean("flyway", org.flywaydb.core.Flyway.class);
                new ProbeInitializer().initialize(context);
                context.refresh();
                assertFalse(context.getBeanFactory().containsSingleton("lazyDataSource"));
            }
        } finally {
            restore("dak.enabled", enabled);
            restore("dak.outputDirectory", output);
        }
    }

    /** A DataSource that is never used: only its type matters to the probe. */
    public static class StubDataSource implements javax.sql.DataSource {
        @Override public java.sql.Connection getConnection() { throw new UnsupportedOperationException(); }
        @Override public java.sql.Connection getConnection(String user, String password) {
            throw new UnsupportedOperationException();
        }
        @Override public java.io.PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(java.io.PrintWriter out) {}
        @Override public void setLoginTimeout(int seconds) {}
        @Override public int getLoginTimeout() { return 0; }
        @Override public java.util.logging.Logger getParentLogger() { return java.util.logging.Logger.getGlobal(); }
        @Override public <T> T unwrap(Class<T> iface) { throw new UnsupportedOperationException(); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }

    private static String beanJson(String json, String name) {
        int start = json.indexOf("\"name\":\"" + name + "\"");
        assertTrue(start >= 0, json);
        return json.substring(start, json.indexOf('}', start));
    }

    interface RunnerContract extends org.springframework.boot.CommandLineRunner {}
    static class RunnerBase implements RunnerContract {
        @Override public void run(String... args) {}
    }
    static class InheritedRunner extends RunnerBase {}
    static class StartupRunner implements org.springframework.boot.ApplicationRunner {
        @Override public void run(org.springframework.boot.ApplicationArguments args) {}
    }
    static class StartupListener implements org.springframework.context.ApplicationListener<org.springframework.context.ApplicationEvent> {
        @Override public void onApplicationEvent(org.springframework.context.ApplicationEvent event) {}
    }
    static class ConnectionLifecycle implements org.springframework.context.SmartLifecycle {
        @Override public void start() {}
        @Override public void stop() {}
        @Override public boolean isRunning() { return false; }
    }
}
