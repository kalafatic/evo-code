package eu.kalafatic.evocode.persistence.internal;

import eu.kalafatic.evocode.core.config.ConfigurationService;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.lifecycle.EvoCodeLifecycle;
import eu.kalafatic.evocode.core.lifecycle.LifecycleStage;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.service.BuildResultService;
import eu.kalafatic.evocode.core.service.CandidateService;
import eu.kalafatic.evocode.core.service.ChangeSetService;
import eu.kalafatic.evocode.core.service.DelegationService;
import eu.kalafatic.evocode.core.service.ExecutionAuditService;
import eu.kalafatic.evocode.core.service.EtoWorkflowService;
import eu.kalafatic.evocode.core.service.ExperienceService;
import eu.kalafatic.evocode.core.service.HandoffService;
import eu.kalafatic.evocode.core.service.InterventionService;
import eu.kalafatic.evocode.core.service.ModelPerformanceService;
import eu.kalafatic.evocode.core.service.ProcessService;
import eu.kalafatic.evocode.core.service.ReviewService;
import eu.kalafatic.evocode.core.service.ServiceAvailabilityGate;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.VerificationService;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.config.DurableConfigurationService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.events.EventLog;
import eu.kalafatic.evocode.persistence.recovery.EtoRecoveryService;
import eu.kalafatic.evocode.persistence.recovery.SessionRecoveryService;
import eu.kalafatic.evocode.persistence.service.SqliteAttachmentService;
import eu.kalafatic.evocode.persistence.service.SqliteAdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.service.SqliteBuildResultService;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
import eu.kalafatic.evocode.persistence.service.SqliteChangeSetService;
import eu.kalafatic.evocode.persistence.service.SqliteDelegationService;
import eu.kalafatic.evocode.persistence.service.SqliteEtoWorkflowService;
import eu.kalafatic.evocode.persistence.service.SqliteExecutionAuditService;
import eu.kalafatic.evocode.persistence.service.SqliteExperienceService;
import eu.kalafatic.evocode.persistence.service.SqliteHandoffService;
import eu.kalafatic.evocode.persistence.service.SqliteInterventionService;
import eu.kalafatic.evocode.persistence.service.SqliteModelPerformanceService;
import eu.kalafatic.evocode.persistence.service.SqliteProcessService;
import eu.kalafatic.evocode.persistence.service.SqliteReviewService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteVerificationService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;

import java.util.Dictionary;
import java.util.Hashtable;

/**
 * Wires the persistence layer in OSGi: SQLite database, migrations, durable
 * configuration, SQLite-backed session/workspace/review services and restart recovery.
 *
 * <p>SQLite-backed services register with a higher service ranking so consumers prefer
 * them over the in-memory fallbacks of the harness/repositories bundles. Startup
 * retries through a service-availability gate; bundle start order is irrelevant.</p>
 */
public final class PersistenceActivator implements BundleActivator {

    private BundleContext context;
    private ServiceRegistration<SessionService> sessionRegistration;
    private ServiceRegistration<WorkspaceService> workspaceRegistration;
    private ServiceRegistration<ReviewService> reviewRegistration;
    private ServiceRegistration<ExecutionAuditService> auditRegistration;
    private ServiceRegistration<ChangeSetService> changeSetRegistration;
    private ServiceRegistration<VerificationService> verificationRegistration;
    private ServiceRegistration<EventLog> eventLogRegistration;
    private ServiceRegistration<ProcessService> processRegistration;
    private ServiceRegistration<BuildResultService> buildResultRegistration;
    private ServiceRegistration<HandoffService> handoffRegistration;
    private ServiceRegistration<DelegationService> delegationRegistration;
    private ServiceRegistration<ExperienceService> experienceRegistration;
    private ServiceRegistration<ModelPerformanceService> modelPerformanceRegistration;
    private ServiceRegistration<CandidateService> candidateRegistration;
    private ServiceRegistration<InterventionService> interventionRegistration;
    private ServiceRegistration<AttachmentService> attachmentRegistration;
    private ServiceRegistration<EtoWorkflowService> etoRegistration;
    private ServiceRegistration<AdaptiveIntelligenceService> adaptiveIntelligenceRegistration;
    private EventLog eventLog;
    private DurableConfigurationService durableConfig;
    private ServiceRegistration<ConfigurationService> configRegistration;
    private SqliteDatabaseManager database;
    private ServiceAvailabilityGate gate;

    @Override
    public void start(BundleContext context) {
        this.context = context;
        gate = new ServiceAvailabilityGate(context, new Class<?>[]{
                ConfigurationService.class, EventBus.class, EvoCodeLifecycle.class},
                this::wire);
        gate.runIfAvailable();
    }

    private void wire() {
        ConfigurationService coreConfig = context.getService(
                context.getServiceReference(ConfigurationService.class));
        EventBus eventBus = context.getService(context.getServiceReference(EventBus.class));
        EvoCodeLifecycle lifecycle = context.getService(
                context.getServiceReference(EvoCodeLifecycle.class));
        CoreConfiguration configuration = coreConfig.getConfiguration();

        try {
            java.nio.file.Files.createDirectories(configuration.dataDir());
            database = new SqliteDatabaseManager(
                    configuration.dataDir().resolve("evo-code.db"));
            new SchemaMigrationService(database).migrate();

            durableConfig = new DurableConfigurationService(configuration.dataDir(),
                    configuration);

            SqliteWorkspaceService workspaceService =
                    new SqliteWorkspaceService(database, eventBus);
            SqliteReviewService reviewService = new SqliteReviewService(database);
            SqliteExecutionAuditService auditService =
                    new SqliteExecutionAuditService(database);
            SqliteChangeSetService changeSetService =
                    new SqliteChangeSetService(database);
            SqliteVerificationService verificationService =
                    new SqliteVerificationService(database);
            SqliteProcessService processService = new SqliteProcessService(database);
            SqliteBuildResultService buildResultService =
                    new SqliteBuildResultService(database);
            SqliteHandoffService handoffService = new SqliteHandoffService(database);
            SqliteDelegationService delegationService =
                    new SqliteDelegationService(database);
            SqliteExperienceService experienceService =
                    new SqliteExperienceService(database);
            SqliteModelPerformanceService modelPerformanceService =
                    new SqliteModelPerformanceService(database);
            SqliteCandidateService candidateService = new SqliteCandidateService(database);
            SqliteInterventionService interventionService =
                    new SqliteInterventionService(database);
            SqliteAttachmentService attachmentService =
                    new SqliteAttachmentService(database, configuration.dataDir());
            SqliteEtoWorkflowService etoWorkflowService =
                    new SqliteEtoWorkflowService(database);
            SqliteAdaptiveIntelligenceService adaptiveIntelligenceService =
                    new SqliteAdaptiveIntelligenceService(database);
            SqliteSessionService sessionService =
                    new SqliteSessionService(database, eventBus, workspaceService,
                            changeSetService, verificationService, reviewService,
                            auditService);
            sessionService.setAttachmentService(attachmentService);

            eventLog = new EventLog(database, eventBus);

            Dictionary<String, Object> highRanking = new Hashtable<>();
            highRanking.put("service.ranking", 10);
            sessionRegistration = context.registerService(SessionService.class,
                    sessionService, highRanking);
            workspaceRegistration = context.registerService(WorkspaceService.class,
                    workspaceService, highRanking);
            configRegistration = context.registerService(ConfigurationService.class,
                    durableConfig, highRanking);
            reviewRegistration = context.registerService(ReviewService.class,
                    reviewService, highRanking);
            auditRegistration = context.registerService(ExecutionAuditService.class,
                    auditService, highRanking);
            changeSetRegistration = context.registerService(ChangeSetService.class,
                    changeSetService, highRanking);
            verificationRegistration = context.registerService(VerificationService.class,
                    verificationService, highRanking);
            eventLogRegistration = context.registerService(EventLog.class, eventLog,
                    highRanking);
            processRegistration = context.registerService(ProcessService.class,
                    processService, highRanking);
            buildResultRegistration = context.registerService(BuildResultService.class,
                    buildResultService, highRanking);
            handoffRegistration = context.registerService(HandoffService.class,
                    handoffService, highRanking);
            delegationRegistration = context.registerService(DelegationService.class,
                    delegationService, highRanking);
            experienceRegistration = context.registerService(ExperienceService.class,
                    experienceService, highRanking);
            modelPerformanceRegistration = context.registerService(
                    ModelPerformanceService.class, modelPerformanceService, highRanking);
            candidateRegistration = context.registerService(CandidateService.class,
                    candidateService, highRanking);
            interventionRegistration = context.registerService(InterventionService.class,
                    interventionService, highRanking);
            attachmentRegistration = context.registerService(AttachmentService.class,
                    attachmentService, highRanking);
            etoRegistration = context.registerService(EtoWorkflowService.class,
                    etoWorkflowService, highRanking);
            adaptiveIntelligenceRegistration = context.registerService(
                    AdaptiveIntelligenceService.class, adaptiveIntelligenceService, highRanking);

            // Restart recovery runs only for the primary server. A transient/secondary
            // process (a CLI command, or a second EVO-Code instance) that finds the
            // configured HTTP port already occupied must not touch in-flight sessions:
            // the live server owns their execution state, and marking a genuinely
            // RUNNING session FAILED would corrupt active work.
            int httpPort = durableConfig.getConfiguration().httpPort();
            if (httpPort <= 0
                    || eu.kalafatic.evocode.core.port.PortInspector.occupant(httpPort).isEmpty()) {
                new SessionRecoveryService(sessionService, workspaceService,
                        handoffService, processService).recover();
                new eu.kalafatic.evocode.persistence.recovery.DelegationRecoveryService(
                        sessionService, workspaceService, delegationService, auditService)
                        .recover();
                new eu.kalafatic.evocode.persistence.recovery.CandidateRecoveryService(
                        sessionService, workspaceService, candidateService).recover();
                new EtoRecoveryService(etoWorkflowService).recover();
            } else {
                EvoCodeLog.info("recovery", "Configured HTTP port " + httpPort
                        + " already in use — skipping restart recovery "
                        + "(not the primary server)");
            }

            lifecycle.registerAction(LifecycleStage.PERSISTENCE, "persistence-services",
                    new EvoCodeLifecycle.LifecycleAction() {
                        @Override
                        public void start() {
                            EvoCodeLog.info("persistence", "SQLite persistence started ("
                                    + configuration.dataDir().resolve("evo-code.db") + ")");
                        }

                        @Override
                        public void stop() {
                            EvoCodeLog.info("persistence", "SQLite persistence stopped");
                        }
                    });
            lifecycle.startThrough(LifecycleStage.PERSISTENCE);
        } catch (Exception e) {
            EvoCodeLog.error("persistence", "Failed to initialize persistence", e);
        }
    }

    @Override
    public void stop(BundleContext context) {
        if (sessionRegistration != null) {
            sessionRegistration.unregister();
        }
        if (workspaceRegistration != null) {
            workspaceRegistration.unregister();
        }
        if (configRegistration != null) {
            configRegistration.unregister();
        }
        if (reviewRegistration != null) {
            reviewRegistration.unregister();
        }
        if (auditRegistration != null) {
            auditRegistration.unregister();
        }
        if (changeSetRegistration != null) {
            changeSetRegistration.unregister();
        }
        if (verificationRegistration != null) {
            verificationRegistration.unregister();
        }
        if (eventLog != null) {
            eventLog.close();
        }
        if (eventLogRegistration != null) {
            eventLogRegistration.unregister();
        }
        if (processRegistration != null) {
            processRegistration.unregister();
        }
        if (buildResultRegistration != null) {
            buildResultRegistration.unregister();
        }
        if (handoffRegistration != null) {
            handoffRegistration.unregister();
        }
        if (delegationRegistration != null) {
            delegationRegistration.unregister();
        }
        if (experienceRegistration != null) {
            experienceRegistration.unregister();
        }
        if (modelPerformanceRegistration != null) {
            modelPerformanceRegistration.unregister();
        }
        if (candidateRegistration != null) {
            candidateRegistration.unregister();
        }
        if (interventionRegistration != null) {
            interventionRegistration.unregister();
        }
        if (attachmentRegistration != null) {
            attachmentRegistration.unregister();
        }
        if (etoRegistration != null) {
            etoRegistration.unregister();
        }
        if (adaptiveIntelligenceRegistration != null) {
            adaptiveIntelligenceRegistration.unregister();
        }
        if (database != null) {
            database.close();
        }
        if (gate != null) {
            gate.close();
        }
        sessionRegistration = null;
        workspaceRegistration = null;
        configRegistration = null;
        reviewRegistration = null;
        auditRegistration = null;
        changeSetRegistration = null;
        verificationRegistration = null;
        eventLogRegistration = null;
        processRegistration = null;
        buildResultRegistration = null;
        handoffRegistration = null;
        delegationRegistration = null;
        experienceRegistration = null;
        modelPerformanceRegistration = null;
        candidateRegistration = null;
        interventionRegistration = null;
        attachmentRegistration = null;
        etoRegistration = null;
        eventLog = null;
        durableConfig = null;
        database = null;
    }
}
