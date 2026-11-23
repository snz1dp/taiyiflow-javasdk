package io.taiyiflow.sdk.starter;

import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.browser.BrowserRuntime;
import io.taiyiflow.sdk.worker.DigitalWorker;
import io.taiyiflow.sdk.worker.WorkerIdentityValidator;
import io.taiyiflow.sdk.worker.auth.WorkerAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaiyiFlowBrowserAutoConfigurationTest {

    @Test
    void assemblesBrowserCoreAndWorkerWhenBrowserDependencyIsPresent(@TempDir Path workspace) {
        runner(workspace)
                .withConfiguration(AutoConfigurations.of(
                        TaiyiFlowAutoConfiguration.class,
                        TaiyiFlowBrowserAutoConfiguration.class,
                        DigitalWorkerAutoConfiguration.class))
                .withPropertyValues(
                        "taiyiflow.browser.mode=HEADLESS",
                        "taiyiflow.browser.allowed-hosts=example.com")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    TaiyiAgent agent = context.getBean(TaiyiAgent.class);
                    assertNotNull(context.getBean(DigitalWorker.class));
                    assertNotNull(context.getBean(BrowserRuntime.class));
                    assertTrue(agent.getPluginManager().hasHandler("taiyiflow-in-chrome__tabs_create"));
                });
    }

    @Test
    void stillAssemblesCoreAndWorkerWhenBrowserDependencyIsMissing(@TempDir Path workspace) {
        runner(workspace)
                .withConfiguration(AutoConfigurations.of(
                        TaiyiFlowAutoConfiguration.class,
                        TaiyiFlowBrowserAutoConfiguration.class,
                        DigitalWorkerAutoConfiguration.class))
                .withClassLoader(new FilteredClassLoader("io.taiyiflow.sdk.browser"))
                .withPropertyValues("taiyiflow.browser.mode=HEADLESS")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean(TaiyiAgent.class));
                    assertNotNull(context.getBean(DigitalWorker.class));
                    assertFalse(context.containsBean("taiyiFlowBrowserRuntime"));
                });
    }

    @Test
    void stillAssemblesCoreAndWorkerWhenPlaywrightIsMissing(@TempDir Path workspace) {
        runner(workspace)
                .withConfiguration(AutoConfigurations.of(
                        TaiyiFlowAutoConfiguration.class,
                        TaiyiFlowBrowserAutoConfiguration.class,
                        DigitalWorkerAutoConfiguration.class))
                .withClassLoader(new FilteredClassLoader("com.microsoft.playwright"))
                .withPropertyValues("taiyiflow.browser.mode=HEADLESS")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean(TaiyiAgent.class));
                    assertNotNull(context.getBean(DigitalWorker.class));
                    assertFalse(context.containsBean("taiyiFlowBrowserRuntime"));
                });
    }

    private static ApplicationContextRunner runner(Path workspace) {
        return new ApplicationContextRunner()
                .withPropertyValues(
                        "taiyiflow.base-url=http://127.0.0.1:1",
                        "taiyiflow.api-key=test-key",
                        "taiyiflow.flow-id=flow-1",
                        "taiyiflow.sandbox-root=" + workspace.resolve("sandbox"),
                        "taiyiflow.plugins.shell=false",
                        "taiyiflow.plugins.files=false",
                        "taiyiflow.plugins.search=false",
                        "taiyiflow.worker.enabled=true",
                        "taiyiflow.worker.auto-start=false",
                        "taiyiflow.worker.worker-id=worker-1",
                        "taiyiflow.worker.display-name=Test Worker",
                        "taiyiflow.worker.workspace=" + workspace.resolve("worker"))
                .withBean(WorkerAuth.class, () -> WorkerAuth.apiKey("test-key"))
                .withBean(WorkerIdentityValidator.class, () -> (identity, role, abilities) -> { });
    }
}
