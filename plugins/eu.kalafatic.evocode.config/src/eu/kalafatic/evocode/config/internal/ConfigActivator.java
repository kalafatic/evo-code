package eu.kalafatic.evocode.config.internal;

import eu.kalafatic.evocode.config.credentials.ConfigurationCredentialVault;
import eu.kalafatic.evocode.config.credentials.CredentialVault;
import eu.kalafatic.evocode.config.git.GitAccountManager;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.config.routing.ModelRouter;
import eu.kalafatic.evocode.config.runtime.RuntimeManager;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistry;
import eu.kalafatic.evocode.core.config.ConfigurationService;
import eu.kalafatic.evocode.core.lifecycle.EvoCodeLifecycle;
import eu.kalafatic.evocode.core.lifecycle.LifecycleStage;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.service.ServiceAvailabilityGate;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;

/**
 * Registers the configuration services in OSGi (manual wiring, family convention).
 *
 * <p>The authoritative {@link RuntimeManager} is registered under both the
 * {@link RuntimeRegistry} (management) and {@link ProviderRegistry} (harness) contracts:
 * one registry, two views. ENR through its Ollama-compatible API is the seeded default
 * inference runtime, alongside native ENR and the local Ollama instance, when no
 * persisted registrations exist; users can add, edit, disable and remove runtimes at
 * will.
 * Startup retries through a service-availability gate so bundle start order is
 * irrelevant.</p>
 */
public final class ConfigActivator implements BundleActivator {

    private BundleContext context;
    private ServiceRegistration<RuntimeRegistry> runtimeRegistryRegistration;
    private ServiceRegistration<ProviderRegistry> providerRegistryRegistration;
    private ServiceRegistration<ModelRouter> modelRouterRegistration;
    private ServiceRegistration<CredentialVault> vaultRegistration;
    private ServiceRegistration<GitAccountManager> gitAccountRegistration;
    private ServiceRegistration<eu.kalafatic.evocode.config.agent.AgentRegistry>
            agentRegistryRegistration;
    private ServiceRegistration<eu.kalafatic.evocode.config.profile.ProfileRegistry>
            profileRegistryRegistration;
    private ServiceRegistration<eu.kalafatic.evocode.config.system.EvoCodeConfigurationService>
            systemConfigRegistration;
    private ServiceAvailabilityGate gate;
    private eu.kalafatic.evocode.core.service.DynamicServiceLookup services;

    @Override
    public void start(BundleContext context) {
        this.context = context;
        gate = new ServiceAvailabilityGate(context, new Class<?>[]{
                ConfigurationService.class, EvoCodeLifecycle.class}, this::wire);
        gate.runIfAvailable();
    }

    private void wire() {
        EvoCodeLifecycle lifecycle = context.getService(
                context.getServiceReference(EvoCodeLifecycle.class));

        // Resolve the configuration service at call time: the durable encrypted
        // implementation registers later with a higher ranking and must win.
        services = new eu.kalafatic.evocode.core.service.DynamicServiceLookup(context);
        ConfigurationService configurationService = new DeferredConfigurationService(services);

        DefaultModelRouter modelRouter = new DefaultModelRouter();
        CredentialVault vault = new ConfigurationCredentialVault(configurationService);
        GitAccountManager gitAccounts = new GitAccountManager(vault);
        RuntimeManager runtimeManager = RuntimeManager.create(configurationService,
                vault, modelRouter);
        var agentRegistry = new eu.kalafatic.evocode.config.agent.DefaultAgentRegistry(
                new eu.kalafatic.evocode.config.agent.JsonFileAgentStore(
                        configurationService.getConfiguration().dataDir()));
        var profileRegistry = new eu.kalafatic.evocode.config.profile.DefaultProfileRegistry(
                new eu.kalafatic.evocode.config.profile.JsonFileProfileStore(
                        configurationService.getConfiguration().dataDir()));

        runtimeRegistryRegistration = context.registerService(RuntimeRegistry.class,
                runtimeManager, null);
        providerRegistryRegistration = context.registerService(ProviderRegistry.class,
                runtimeManager, null);
        modelRouterRegistration = context.registerService(ModelRouter.class,
                modelRouter, null);
        vaultRegistration = context.registerService(CredentialVault.class, vault, null);
        gitAccountRegistration = context.registerService(GitAccountManager.class,
                gitAccounts, null);
        agentRegistryRegistration = context.registerService(
                eu.kalafatic.evocode.config.agent.AgentRegistry.class,
                agentRegistry, null);
        profileRegistryRegistration = context.registerService(
                eu.kalafatic.evocode.config.profile.ProfileRegistry.class,
                profileRegistry, null);
        eu.kalafatic.evocode.config.system.EvoCodeConfigurationService systemConfig =
                new eu.kalafatic.evocode.config.system.EvoCodeConfigurationService(
                        configurationService.getConfiguration().dataDir(),
                        configurationService, runtimeManager);
        systemConfigRegistration = context.registerService(
                eu.kalafatic.evocode.config.system.EvoCodeConfigurationService.class,
                systemConfig, null);

        lifecycle.registerAction(LifecycleStage.PROVIDERS, "provider-services",
                new EvoCodeLifecycle.LifecycleAction() {
                    @Override
                    public void start() {
                        EvoCodeLog.info("config", "Runtime registry started ("
                                + runtimeManager.runtimes().size() + " runtime(s))");
                    }

                    @Override
                    public void stop() {
                        EvoCodeLog.info("config", "Runtime registry stopped");
                    }
                });
        try {
            lifecycle.startThrough(LifecycleStage.PROVIDERS);
        } catch (Exception e) {
            EvoCodeLog.error("config", "Failed to advance lifecycle to PROVIDERS", e);
        }
    }

    @Override
    public void stop(BundleContext context) {
        if (runtimeRegistryRegistration != null) {
            runtimeRegistryRegistration.unregister();
        }
        if (providerRegistryRegistration != null) {
            providerRegistryRegistration.unregister();
        }
        if (modelRouterRegistration != null) {
            modelRouterRegistration.unregister();
        }
        if (vaultRegistration != null) {
            vaultRegistration.unregister();
        }
        if (gitAccountRegistration != null) {
            gitAccountRegistration.unregister();
        }
        if (agentRegistryRegistration != null) {
            agentRegistryRegistration.unregister();
        }
        if (profileRegistryRegistration != null) {
            profileRegistryRegistration.unregister();
        }
        if (systemConfigRegistration != null) {
            systemConfigRegistration.unregister();
        }
        if (services != null) {
            services.close();
        }
        if (gate != null) {
            gate.close();
        }
        runtimeRegistryRegistration = null;
        providerRegistryRegistration = null;
        modelRouterRegistration = null;
        vaultRegistration = null;
        gitAccountRegistration = null;
        profileRegistryRegistration = null;
    }
}
