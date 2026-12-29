package eu.kalafatic.evocode.core.internal;

import eu.kalafatic.evocode.core.CoreRuntime;
import eu.kalafatic.evocode.core.config.ConfigurationService;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.lifecycle.EvoCodeLifecycle;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;

/**
 * Registers the core runtime services in the OSGi service registry.
 *
 * <p>Manual registration follows the established family convention (TRYST
 * {@code ApplicationLifecycleCoordinator} pattern); EVO-Code deliberately does not introduce a
 * second DI framework next to OSGi.</p>
 */
public final class CoreActivator implements BundleActivator {

    private CoreRuntime runtime;
    private ServiceRegistration<EventBus> eventBusRegistration;
    private ServiceRegistration<EvoCodeLifecycle> lifecycleRegistration;
    private ServiceRegistration<ConfigurationService> configurationRegistration;

    @Override
    public void start(BundleContext context) {
        runtime = new CoreRuntime();
        runtime.start();
        eventBusRegistration = context.registerService(EventBus.class, runtime, null);
        lifecycleRegistration = context.registerService(EvoCodeLifecycle.class, runtime, null);
        configurationRegistration = context.registerService(ConfigurationService.class, runtime, null);
        EvoCodeLog.info("core", "EVO-Code core services registered in OSGi");
    }

    @Override
    public void stop(BundleContext context) {
        if (eventBusRegistration != null) {
            eventBusRegistration.unregister();
        }
        if (lifecycleRegistration != null) {
            lifecycleRegistration.unregister();
        }
        if (configurationRegistration != null) {
            configurationRegistration.unregister();
        }
        if (runtime != null) {
            runtime.stop();
        }
        runtime = null;
    }
}
