package com.veertu.plugin.anka;

import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.IdCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import com.veertu.ankaMgmtSdk.*;
import com.veertu.ankaMgmtSdk.exceptions.AnkaMgmtException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.Extension;
import hudson.Util;
import hudson.model.*;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.AccessControlled;
import hudson.util.Secret;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import hudson.slaves.SlaveComputer;
import hudson.util.ListBoxModel;
import jenkins.model.Jenkins;
import jenkins.slaves.iterators.api.NodeIterator;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

import javax.annotation.Nullable;

import static java.lang.Thread.sleep;

public class AnkaMgmtCloud extends Cloud {
    private static final java.util.logging.Logger MgmtLogger = java.util.logging.Logger.getLogger("anka-host");
    private List<AnkaCloudSlaveTemplate> templates;
    private final String ankaMgmtUrl;
    private final String credentialsId;
    /**
     * Jenkins credential id ({@link StringCredentials} / Secret text) whose value is the controller
     * Root CA PEM. Prefer this over legacy {@link #rootCA}.
     */
    private final String rootCaCredentialsId;
    /**
     * @deprecated Inline PEM stored in cloud config (visible in XML). Use {@link #rootCaCredentialsId}.
     */
    @Deprecated
    private String rootCA;
    private final boolean skipTLSVerification;
    protected int maxConnections = 50;
    protected int connectionKeepAliveSeconds = 120;
    private transient AnkaAPI ankaAPI;
    private int cloudInstanceCap;
    private transient ReentrantLock nodeNumLock = new ReentrantLock();
    private int vmPollTime;
    private transient List<DynamicSlaveTemplate> dynamicTemplates;
    private int launchTimeout;
    private int maxLaunchRetries;
    private int launchRetryWaitTime;
    private int sshLaunchDelaySeconds;
    private int vmIPAssignWaitSeconds;
    private int vmIPAssignRetries;
    private String durabilityMode = "durable";
    /**
     * Jenkins credential id ({@link AnkaLabelsApiTokenCredentials}) whose secret is the Labels API bearer token.
     * When null or empty, the labels API is disabled for this cloud.
     */
    private String labelsApiTokenCredentialsId;
    /**
     * @deprecated Inline token stored in cloud config. Use {@link #labelsApiTokenCredentialsId}.
     */
    @Deprecated
    private Secret labelsApiToken;

    @DataBoundConstructor
    public AnkaMgmtCloud(String ankaMgmtUrl, String cloudName, String credentialsId, String rootCaCredentialsId, boolean skipTLSVerification, List<AnkaCloudSlaveTemplate> templates, int cloudInstanceCap) {
        super(cloudName);
        if (cloudInstanceCap < 0) {
            this.cloudInstanceCap = 0; // zero means unlimited
        }
        this.cloudInstanceCap = cloudInstanceCap;
        this.ankaMgmtUrl = ankaMgmtUrl;
        if (templates == null) {
            this.templates = Collections.emptyList();
        } else {
            this.templates = templates;
        }
        this.credentialsId = credentialsId;
        this.rootCaCredentialsId = Util.fixEmptyAndTrim(rootCaCredentialsId);

        this.dynamicTemplates = Collections.synchronizedList(new ArrayList<>());

        Log("Init Anka Cloud");
        this.skipTLSVerification = skipTLSVerification;

        createAnkaAPIObject();
    }

    /**
     * @deprecated Retained for Configuration as Code and older serialized configs that inlined PEM.
     *             Configure the cloud {@code rootCaCredentialsId} (Secret text credential id) instead.
     */
    @Deprecated
    @DataBoundSetter
    public void setRootCA(String rootCA) {
        this.rootCA = rootCA != null && !rootCA.trim().isEmpty() ? rootCA.trim() : null;
    }

    /**
     * Resolves the controller Root CA PEM from {@link #rootCaCredentialsId}, falling back to legacy {@link #rootCA}.
     */
    private String resolveRootCaPem() {
        if (rootCaCredentialsId != null && !rootCaCredentialsId.isEmpty()) {
            StringCredentials stringCred = CredentialsProvider.lookupCredentialsInItemGroup(
                            StringCredentials.class,
                            Jenkins.get(),
                            null,
                            null
                    ).stream()
                    .filter(c -> rootCaCredentialsId.equals(c.getId()))
                    .findFirst()
                    .orElse(null);
            if (stringCred != null) {
                return stringCred.getSecret().getPlainText();
            }
            Log("Root CA credential id '%s' was not found or is not a Secret text credential", rootCaCredentialsId);
        }
        if (rootCA != null && !rootCA.isEmpty()) {
            Log("WARNING: Anka cloud '%s' uses inline Controller Root CA PEM in the cloud configuration (deprecated). "
                            + "Create a Jenkins \"Secret text\" credential with the PEM and set \"Controller Root CA credential\" instead.",
                    getCloudName());
            return rootCA;
        }
        return null;
    }

    public static void markFuture(AnkaMgmtCloud cloud, AbstractAnkaSlave abstractAnkaSlave) {
        ImageSaver.markFuture(cloud, abstractAnkaSlave);
    }

    @SuppressFBWarnings(value = "NM_METHOD_NAMING_CONVENTION",
            justification = "InternalLog/Log form the plugin's established logging facade used throughout the codebase; renaming is an API change for no functional gain.")
    private static void InternalLog(Slave slave, SlaveComputer slaveComputer, TaskListener listener, String format, Object... args) {
        String s = "";
        if (slave != null) s = String.format("[%s] ", slave.getNodeName());
        if (slaveComputer != null) s = String.format("[%s] ", slaveComputer.getName());
        s = s + String.format(format, args);
        s = AnkaLog.prefix(s);
        s = s + "\n";
        if (listener != null) listener.getLogger().print(s);
        MgmtLogger.log(Level.INFO, s);
    }

    @SuppressFBWarnings(value = "NM_METHOD_NAMING_CONVENTION",
            justification = "Log is the plugin's established logging facade used throughout the codebase.")
    public static void Log(String msg) {
        InternalLog(null, null, null, msg);
    }

    @SuppressFBWarnings(value = "NM_METHOD_NAMING_CONVENTION",
            justification = "Log is the plugin's established logging facade used throughout the codebase.")
    public static void Log(String format, Object... args) {
        InternalLog(null, null, null, format, args);
    }

    @SuppressFBWarnings(value = "NM_METHOD_NAMING_CONVENTION",
            justification = "Log is the plugin's established logging facade used throughout the codebase.")
    public static void Log(Slave slave, TaskListener listener, String msg) {
        InternalLog(slave, null, listener, msg);
    }

    @SuppressFBWarnings(value = "NM_METHOD_NAMING_CONVENTION",
            justification = "Log is the plugin's established logging facade used throughout the codebase.")
    public static void Log(SlaveComputer slave, TaskListener listener, String format, Object... args) {
        InternalLog(null, slave, listener, format, args);
    }

    public static List<AnkaMgmtCloud> getAnkaClouds() {
        List<AnkaMgmtCloud> clouds = new ArrayList<AnkaMgmtCloud>();
        final Jenkins jenkins = Jenkins.get();
        for (Cloud cloud : jenkins.clouds) {
            if (cloud instanceof AnkaMgmtCloud) {
                AnkaMgmtCloud ankaCloud = (AnkaMgmtCloud) cloud;
                clouds.add(ankaCloud);
            }
        }
        return clouds;
    }

    public static AnkaMgmtCloud getCloudThatHasImage(String masterVMID) {
        final Jenkins jenkins = Jenkins.get();
        for (Cloud cloud : jenkins.clouds) {
            if (cloud instanceof AnkaMgmtCloud) {
                AnkaMgmtCloud ankaCloud = (AnkaMgmtCloud) cloud;
                if (ankaCloud.hasMasterVm(masterVMID)) {
                    return ankaCloud;
                }
            }
        }
        return null;
    }

    public static AnkaMgmtCloud get(String cloudName) {
        return (AnkaMgmtCloud) Jenkins.get().getCloud(cloudName);
    }

    /**
     * Per-cloud, per-template set of node names this cloud has provisioned but that have not yet
     * consumed a unit of queued demand (i.e. have not yet accepted a task) nor terminated.
     * {@link #provision} subtracts the size of these sets from the requested workload so a burst of
     * demand does not start more VMs than are actually needed.
     *
     * <p>Nodes are tracked by identity (unique node name) and stay reserved across the whole
     * provision -> boot -> connect -> dispatch window. Releasing only when a node accepts its first
     * task ({@link AnkaCloudComputer#taskAccepted}) or is removed ({@link AnkaCloudComputer#onRemoved})
     * -- rather than the moment it connects -- is what closes the dispatch gap: a connected-but-idle
     * node whose queued job has not been dispatched yet still counts, so it is not re-provisioned as a
     * duplicate. Process-wide and guarded by its own monitor.
     */
    static final Map<String, Map<String, Set<String>>> INSTANCES_IN_PROGRESS = new HashMap<>();

    private static String getTemplateId(AnkaCloudSlaveTemplate template) {
        return template.getMasterVmId() + ":" + template.getTag() + ":" + template.getLabelString();
    }

    /** Reserve a just-provisioned node as in-progress capacity for its template. */
    void reserveInstanceInProgress(AnkaCloudSlaveTemplate template, String nodeName) {
        if (nodeName == null) {
            return;
        }
        synchronized (INSTANCES_IN_PROGRESS) {
            INSTANCES_IN_PROGRESS
                    .computeIfAbsent(getCloudName(), unused -> new HashMap<>())
                    .computeIfAbsent(getTemplateId(template), unused -> new HashSet<>())
                    .add(nodeName);
        }
    }

    /**
     * Release a node once it has consumed demand (accepted a task) or terminated. Idempotent and
     * keyed only by node name (names are unique) so it is safe to call from multiple lifecycle hooks.
     */
    void releaseInstanceInProgress(String nodeName) {
        if (nodeName == null) {
            return;
        }
        synchronized (INSTANCES_IN_PROGRESS) {
            Map<String, Set<String>> forCloud = INSTANCES_IN_PROGRESS.get(getCloudName());
            if (forCloud == null) {
                return;
            }
            Iterator<Map.Entry<String, Set<String>>> it = forCloud.entrySet().iterator();
            while (it.hasNext()) {
                Set<String> nodeNames = it.next().getValue();
                if (nodeNames.remove(nodeName) && nodeNames.isEmpty()) {
                    it.remove();
                }
            }
            if (forCloud.isEmpty()) {
                INSTANCES_IN_PROGRESS.remove(getCloudName());
            }
        }
    }

    int countInstancesInProgress(AnkaCloudSlaveTemplate template) {
        synchronized (INSTANCES_IN_PROGRESS) {
            Map<String, Set<String>> forCloud = INSTANCES_IN_PROGRESS.get(getCloudName());
            if (forCloud == null) {
                return 0;
            }
            Set<String> nodeNames = forCloud.get(getTemplateId(template));
            return nodeNames == null ? 0 : nodeNames.size();
        }
    }

    public int getLaunchTimeout() {
        if (launchTimeout <= 0) {
            return AnkaLauncher.defaultLaunchTimeoutSeconds;
        }
        return launchTimeout;
    }

    @DataBoundSetter
    public void setLaunchTimeout(int launchTimeout) {
        this.launchTimeout = launchTimeout;
    }

    public int getMaxLaunchRetries() {
        if (maxLaunchRetries <= 0) {
            return AnkaLauncher.defaultMaxNumRetries;
        }
        return maxLaunchRetries;
    }

    @DataBoundSetter
    public void setMaxLaunchRetries(int maxLaunchRetries) {
        this.maxLaunchRetries = maxLaunchRetries;
    }

    public int getLaunchRetryWaitTime() {
        if (launchRetryWaitTime <= 0) {
            return AnkaLauncher.defaultRetryWaitTime;
        }
        return launchRetryWaitTime;
    }

    @DataBoundSetter
    public void setLaunchRetryWaitTime(int launchRetryWaitTime) {
        this.launchRetryWaitTime = launchRetryWaitTime;
    }

    public int getSshLaunchDelaySeconds() {
        if (sshLaunchDelaySeconds <= 0) {
            return AnkaLauncher.defaultSSHPortWaitTimeoutSeconds;
        }
        return sshLaunchDelaySeconds;
    }

    @DataBoundSetter
    public void setSshLaunchDelaySeconds(int sshLaunchDelaySeconds) {
        this.sshLaunchDelaySeconds = sshLaunchDelaySeconds;
    }

    public int getVmIPAssignWaitSeconds() {
        if (vmIPAssignWaitSeconds <= 0) {
            return AnkaLauncher.defaultVmIPAssignWaitSeconds;
        }
        return vmIPAssignWaitSeconds;
    }

    @DataBoundSetter
    public void setVmIPAssignWaitSeconds(int vmIPAssignWaitSeconds) {
        this.vmIPAssignWaitSeconds = vmIPAssignWaitSeconds;
    }

    public int getVmIPAssignRetries() {
        if (vmIPAssignRetries <= 0) {
            return AnkaLauncher.defaultVmIPAssignRetries;
        }
        return vmIPAssignRetries;
    }

    @DataBoundSetter
    public void setVmIPAssignRetries(int vmIPAssignRetries) {
        this.vmIPAssignRetries = vmIPAssignRetries;
    }

    public String getDurabilityMode() {
        return durabilityMode;
    }

    @DataBoundSetter
    public void setDurabilityMode(String durabilityMode) {
        this.durabilityMode = durabilityMode;
    }

    public int getMonitorRecurrenceMinutes() {
        return AnkaSlaveMonitor.getMonitorRecurrenceMinutes();
    }

    @DataBoundSetter
    public void setMonitorRecurrenceMinutes(int minutes) {
        AnkaSlaveMonitor.setMonitorRecurrenceMinutes(minutes);
    }

    public int getMaxConnections() {
        return maxConnections;
    }

    @DataBoundSetter
    public void setMaxConnections(int maxConnections) {
        this.maxConnections = maxConnections;
    }

    public int getConnectionKeepAliveSeconds() {
        return connectionKeepAliveSeconds;
    }

    @DataBoundSetter
    public void setConnectionKeepAliveSeconds(int connectionKeepAliveSeconds) {
        this.connectionKeepAliveSeconds = connectionKeepAliveSeconds;
    }

    private void createAnkaAPIObject() {
        if (maxConnections == 0) {
            maxConnections = 50;
        }
        if (connectionKeepAliveSeconds == 0) {
            connectionKeepAliveSeconds = 120;
        }
        if (vmPollTime <= 0) {
            vmPollTime = 5000;
        }

        String[] mgmtURLS;
        if (ankaMgmtUrl.contains(",")) {
            mgmtURLS = ankaMgmtUrl.split(",");
        } else {
            mgmtURLS = new String[]{ankaMgmtUrl};
        }

        Credentials credentials = CredentialsProvider.lookupCredentialsInItemGroup(
                        Credentials.class,
                        Jenkins.get(),
                        null,
                        null
                ).stream()
                .filter(c -> {
                    if (c instanceof IdCredentials) {
                        return ((IdCredentials) c).getId().equals(credentialsId);
                    } else if (c instanceof CertCredentials) {
                        return ((CertCredentials) c).getId().equals(credentialsId);
                    }

                    return false;
                })
                .findFirst()
                .orElse(null);

        final String resolvedRootCaPem = resolveRootCaPem();

        if (credentials instanceof StringCredentialsImpl) {
            StringCredentialsImpl stringCreds = (StringCredentialsImpl) credentials;
            String secret = stringCreds.getSecret().getPlainText();

            ankaAPI = new AnkaAPI(List.of(mgmtURLS), skipTLSVerification, resolvedRootCaPem, stringCreds.getId(), secret);

        } else if (credentials instanceof StandardUsernamePasswordCredentials) {
            StandardUsernamePasswordCredentials userPassCreds = (StandardUsernamePasswordCredentials) credentials;
            String secret = userPassCreds.getPassword().getPlainText();
            ankaAPI = new AnkaAPI(List.of(mgmtURLS), skipTLSVerification, resolvedRootCaPem, userPassCreds.getUsername(), secret);

        } else if (credentials instanceof CertCredentials) {
            CertCredentials certCredentials = (CertCredentials) credentials;
            String clientCertificate = certCredentials.getClientCertificate();
            String clientKey = certCredentials.getClientKey();
            if (clientCertificate == null
                    || clientCertificate.isEmpty()
                    || clientKey == null
                    || clientKey.isEmpty()) {
                throw new IllegalArgumentException("Both client certificate and key must be provided for certificate authentication");
            }

            ankaAPI = new AnkaAPI(List.of(mgmtURLS),
                    skipTLSVerification,
                    clientCertificate,
                    clientKey,
                    AuthType.CERTIFICATE,
                    resolvedRootCaPem);

        } else {
            ankaAPI = new AnkaAPI(Arrays.asList(mgmtURLS), skipTLSVerification, resolvedRootCaPem);
        }

        ankaAPI.setMaxConnections(maxConnections);
        ankaAPI.setConnectionKeepAliveSeconds(connectionKeepAliveSeconds);
        ankaAPI.setApiAuthLogContext(describeCredential(credentials, credentialsId));
        ankaAPI.setCloudName(getCloudName());
    }

    static String describeCredential(Credentials credentials, String credentialsId) {
        if (credentials instanceof CertCredentials certCredentials) {
            return String.format("mTLS id=%s name=%s", certCredentials.getId(), certCredentials.getName());
        }
        if (credentials instanceof AnkaUakTapCredentials uakTapCredentials) {
            return String.format(
                    "UAK/TAP id=%s description=%s username=%s",
                    uakTapCredentials.getId(),
                    uakTapCredentials.getDescription(),
                    uakTapCredentials.getUsername());
        }
        if (credentials instanceof StandardUsernamePasswordCredentials userPassCredentials) {
            return String.format(
                    "username/password id=%s username=%s",
                    userPassCredentials.getId(),
                    userPassCredentials.getUsername());
        }
        if (credentials instanceof StringCredentialsImpl stringCredentials) {
            return String.format("secret text id=%s", stringCredentials.getId());
        }
        if (credentials instanceof IdCredentials idCredentials) {
            return String.format("id=%s", idCredentials.getId());
        }
        if (Util.fixEmptyAndTrim(credentialsId) != null) {
            return String.format("configured id=%s (not found in credential store)", credentialsId);
        }
        return "none configured";
    }

    /**
     * Checks if the configured credentials are legacy UAK credentials stored as StringCredentials
     * and logs a deprecation warning to encourage users to migrate to UsernamePasswordCredentials.
     */
    private void checkAndWarnLegacyUakCredentials() {
        if (credentialsId == null || credentialsId.trim().isEmpty()) {
            return;
        }

        StringCredentialsImpl stringCreds = CredentialsProvider.lookupCredentialsInItemGroup(
                        StringCredentialsImpl.class,
                        Jenkins.get(),
                        null,
                        null
                ).stream()
                .filter(c -> c.getId().equals(credentialsId))
                .findFirst()
                .orElse(null);

        if (stringCreds != null && isLegacyUakCredential(stringCreds)) {
            Log("WARNING: DEPRECATED: Anka Cloud '%s' is using \"Secret text\" credential type for UAK authentication. " +
                            "Please migrate to \"Username with Password\" credential where Username=UAK_ID and Password=UAK_SECRET. " +
                            "\"Secret text\" support for UAK will be removed in future.",
                    getCloudName());
        }
    }

    /**
     * Determines if a credential instance is likely a legacy UAK credential stored as
     * StringCredentials. The parameter is declared as {@link Object} rather than
     * {@code StringCredentialsImpl} so this method is class-verifiable by the JVM even when the
     * {@code plain-credentials} plugin is absent; the {@code instanceof} check and cast live in
     * the method body, which is only linked when the method is actually invoked.
     */
    private boolean isLegacyUakCredential(Object credObj) {
        if (!(credObj instanceof StringCredentialsImpl)) {
            return false;
        }
        StringCredentialsImpl stringCreds = (StringCredentialsImpl) credObj;
        try {
            String secret = stringCreds.getSecret().getPlainText();
            UakAuthenticator.getRSAPrivateKey(secret);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    protected Object readResolve() {
        this.nodeNumLock = new ReentrantLock();

        // Check for legacy UAK credentials and warn users
        checkAndWarnLegacyUakCredentials();
        
        createAnkaAPIObject();
        if (this.templates == null) {
            this.templates = Collections.emptyList();
        }
        if (this.dynamicTemplates == null) {
            this.dynamicTemplates = Collections.synchronizedList(new ArrayList<>());
        }
        return this;
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    public String getRootCaCredentialsId() {
        return rootCaCredentialsId;
    }

    public final String getCloudName() {
        return name;
    }

    public String getAnkaMgmtUrl() {
        return ankaMgmtUrl;
    }

    public boolean getSkipTLSVerification() {
        return skipTLSVerification;
    }

    public int getCloudInstanceCap() {
        return cloudInstanceCap;
    }

    public void setCloudInstanceCap(int val) {
        cloudInstanceCap = val;
    }

    public int getCloudCapacity() {
        if (cloudInstanceCap < 0) { // smaller than 0 is unlimited
            return Integer.MAX_VALUE;
        }
        if (cloudInstanceCap > 0) {
            return cloudInstanceCap;
        }
        if (ankaAPI != null) {
            try {
                return ankaAPI.getCloudCapacity(); // automatic cloud capacity
            } catch (AnkaMgmtException e) {
                return 1;
            }
        }
        return 0;
    }

    // Jenkins core calls canProvision under the Queue lock (Nodes.load -> trimLabels during
    // startup, QueueListener.onEnterBuildable). An unreachable controller there blocks Jenkins
    // for the connect timeout per label, so automatic capacity is checked only in provision().
    int getCloudCapacityWithoutController() {
        boolean automaticCapacity = cloudInstanceCap == 0 && ankaAPI != null;
        return automaticCapacity ? Integer.MAX_VALUE : getCloudCapacity();
    }

    public NodeCountResponse getNumOfRunningNodesPerLabel(Label label) {
        AnkaCloudSlaveTemplate templateFromLabel = getTemplate(label);
        int numRunningNodes = 0;
        int runningTemplateNodes = 0;
        if (templateFromLabel != null) {
            for (AbstractAnkaSlave ankaNode : NodeIterator.nodes(AbstractAnkaSlave.class)) {
                if (ankaNode.getCloud().getCloudName().equals(this.getCloudName())) {
                    if (label.matches(ankaNode.getTemplate().getLabelSet())) {
                        runningTemplateNodes++;
                    }
                    numRunningNodes++;
                }
            }
        }
        return new NodeCountResponse(numRunningNodes, runningTemplateNodes);
    }

    public List<AnkaVmTemplate> listVmTemplates() {
        if (ankaAPI == null) {
            return new ArrayList<>();
        }
        try {
            return ankaAPI.listTemplates();
        } catch (AnkaMgmtException e) {
            e.printStackTrace();
            Log("Problem connecting to Anka mgmt host");
            return new ArrayList<AnkaVmTemplate>();
        }
    }

    public List<String> getTemplateTags(String masterVmId) {
        if (ankaAPI == null) {
            return new ArrayList<>();
        }
        try {
            return ankaAPI.listTemplateTags(masterVmId);
        } catch (AnkaMgmtException e) {
            e.printStackTrace();
            Log("Problem connecting to Anka mgmt host");
            return new ArrayList<>();
        }
    }

    public List<AnkaCloudSlaveTemplate> getTemplates() {
        if (templates == null) {
            templates = Collections.emptyList();
        }
        return templates;
    }

    public String getLabelsApiTokenCredentialsId() {
        return labelsApiTokenCredentialsId;
    }

    @DataBoundSetter
    public void setLabelsApiTokenCredentialsId(String labelsApiTokenCredentialsId) {
        this.labelsApiTokenCredentialsId = Util.fixEmptyAndTrim(labelsApiTokenCredentialsId);
    }

    /**
     * @deprecated Retained for Configuration as Code and older serialized configs that inlined the token.
     *             Configure {@link #labelsApiTokenCredentialsId} instead.
     */
    @Deprecated
    public Secret getLabelsApiToken() {
        return labelsApiToken;
    }

    /**
     * @deprecated Retained for Configuration as Code and older serialized configs that inlined the token.
     *             Configure {@link #labelsApiTokenCredentialsId} instead.
     */
    @Deprecated
    @DataBoundSetter
    public void setLabelsApiToken(Secret labelsApiToken) {
        this.labelsApiToken = labelsApiToken;
    }

    /**
     * Resolves the Labels API token from {@link #labelsApiTokenCredentialsId}, falling back to legacy {@link #labelsApiToken}.
     */
    @Nullable
    private String resolveLabelsApiTokenPlainText() {
        if (labelsApiTokenCredentialsId != null && !labelsApiTokenCredentialsId.isEmpty()) {
            AnkaLabelsApiTokenCredentials tokenCredentials = CredentialsProvider.lookupCredentialsInItemGroup(
                            AnkaLabelsApiTokenCredentials.class,
                            Jenkins.get(),
                            null,
                            null
                    ).stream()
                    .filter(c -> labelsApiTokenCredentialsId.equals(c.getId()))
                    .findFirst()
                    .orElse(null);
            if (tokenCredentials != null) {
                return tokenCredentials.getToken().getPlainText();
            }
            Log("Labels API token credential id '%s' was not found", labelsApiTokenCredentialsId);
            return null;
        }
        if (labelsApiToken != null && !labelsApiToken.getPlainText().isEmpty()) {
            return labelsApiToken.getPlainText();
        }
        return null;
    }

    /**
     * @return true if a Labels API token is configured (credential id or legacy inline secret).
     */
    public boolean isLabelsApiEnabled() {
        String token = resolveLabelsApiTokenPlainText();
        return token != null && !token.isEmpty();
    }

    /**
     * @return true if at least one Anka cloud has a Labels API token configured.
     */
    static boolean isAnyLabelsApiEnabled() {
        for (Cloud cloud : Jenkins.get().clouds) {
            if (cloud instanceof AnkaMgmtCloud ankaCloud && ankaCloud.isLabelsApiEnabled()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Full Labels API POST URL for this cloud, with the cloud name path-encoded for UI display and client use.
     *
     * @return the URL when a Labels API token is configured; {@code null} when the endpoint is not registered
     */
    @Nullable
    public String getLabelsApiEndpointUrl() {
        if (!isLabelsApiEnabled()) {
            return null;
        }
        String cloudName = Util.fixEmptyAndTrim(getCloudName());
        if (cloudName == null) {
            cloudName = "<cloud-name>";
        }
        String rootUrl = Util.fixNull(Jenkins.get().getRootUrl());
        if (!rootUrl.isEmpty() && !rootUrl.endsWith("/")) {
            rootUrl = rootUrl + "/";
        }
        String encodedCloudName = URLEncoder.encode(cloudName, StandardCharsets.UTF_8).replace("+", "%20");
        return rootUrl + "anka-build-cloud/labels/" + encodedCloudName;
    }

    /**
     * Verifies the caller-supplied token using a constant-time comparison.
     */
    boolean verifyLabelsApiToken(@Nullable String providedPlainText) {
        String configuredToken = resolveLabelsApiTokenPlainText();
        if (configuredToken == null || configuredToken.isEmpty() || providedPlainText == null) {
            return false;
        }
        byte[] a = providedPlainText.getBytes(StandardCharsets.UTF_8);
        byte[] b = configuredToken.getBytes(StandardCharsets.UTF_8);
        if (a.length != b.length) {
            return false;
        }
        return MessageDigest.isEqual(a, b);
    }

    /**
     * Returns a new cloud instance with the same settings as this one but with the static
     * {@link #getTemplates()} list replaced by {@code newTemplates}, including the Labels API token.
     * To persist, call {@link #updateStaticTemplatesAndSave(List)} or
     * {@link #replaceInJenkinsWith(AnkaMgmtCloud)} with this return value.
     */
    public AnkaMgmtCloud copyWithTemplates(List<AnkaCloudSlaveTemplate> newTemplates) {
        AnkaMgmtCloud copy = new AnkaMgmtCloud(
                ankaMgmtUrl,
                getCloudName(),
                credentialsId,
                rootCaCredentialsId,
                skipTLSVerification,
                newTemplates == null ? Collections.emptyList() : newTemplates,
                cloudInstanceCap);
        copy.setRootCA(rootCA);
        copy.setLaunchTimeout(launchTimeout);
        copy.setMaxLaunchRetries(maxLaunchRetries);
        copy.setLaunchRetryWaitTime(launchRetryWaitTime);
        copy.setSshLaunchDelaySeconds(sshLaunchDelaySeconds);
        copy.setVmIPAssignWaitSeconds(vmIPAssignWaitSeconds);
        copy.setVmIPAssignRetries(vmIPAssignRetries);
        copy.setDurabilityMode(durabilityMode);
        copy.setVmPollTime(vmPollTime);
        copy.setMaxConnections(maxConnections);
        copy.setConnectionKeepAliveSeconds(connectionKeepAliveSeconds);
        copy.setLabelsApiTokenCredentialsId(labelsApiTokenCredentialsId);
        copy.setLabelsApiToken(labelsApiToken);
        copy.setMonitorRecurrenceMinutes(getMonitorRecurrenceMinutes());
        return copy;
    }

    /**
     * Replaces static templates on this cloud and persists {@code config.xml}. Mutates the registered
     * cloud instance in place so XStream serializes the updated {@link #templates} field.
     */
    void updateStaticTemplatesAndSave(List<AnkaCloudSlaveTemplate> newTemplates) throws IOException {
        Objects.requireNonNull(newTemplates);
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            Jenkins j = Jenkins.get();
            if (!j.clouds.contains(this)) {
                throw new IOException("Anka cloud '" + getCloudName() + "' is no longer registered on this Jenkins instance");
            }
            this.templates = new ArrayList<>(newTemplates);
        }
        Jenkins.get().save();
    }

    /**
     * Atomically replaces this cloud on Jenkins and saves configuration (runs as {@link ACL#SYSTEM2}).
     */
    public void replaceInJenkinsWith(AnkaMgmtCloud replacement) throws IOException {
        Objects.requireNonNull(replacement);
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            Jenkins j = Jenkins.get();
            if (!j.clouds.contains(this)) {
                throw new IOException("Anka cloud '" + getCloudName() + "' is no longer registered on this Jenkins instance");
            }
            j.clouds.replace(this, replacement);
        }
        Jenkins.get().save();
    }

    public List<DynamicSlaveTemplate> getDynamicTemplates() {
        // Returns a copy of the array since SynchronizedList is not iteration safe

        synchronized (this.dynamicTemplates) {
            return new ArrayList<>(this.dynamicTemplates);
        }
    }

    public List<NodeGroup> getNodeGroups() {
        if (ankaAPI == null) {
            return new ArrayList<>();
        }
        try {
            return ankaAPI.getNodeGroups();
        } catch (AnkaMgmtException e) {
            e.printStackTrace();
            Log("Problem connecting to Anka mgmt host");
            return new ArrayList<>();
        }
    }

    /**
     * Lists node groups for provisioning. Propagates failures so callers can fail closed
     * instead of treating errors as an empty group list.
     */
    public List<NodeGroup> listNodeGroups() throws AnkaMgmtException {
        if (ankaAPI == null) {
            throw new AnkaMgmtException("Anka API is not initialized for cloud '" + name + "'");
        }
        return ankaAPI.getNodeGroups();
    }

    @Override
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "provision must never propagate exceptions to the Jenkins provisioning loop; any failure returns an empty list.")
    public Collection<NodeProvisioner.PlannedNode> provision(CloudState state, int excessWorkload) {
        Label label = state.getLabel();
        List<NodeProvisioner.PlannedNode> plannedNodes = new ArrayList<>();

        Jenkins jenkinsInstance = Jenkins.get();
        if (jenkinsInstance.isQuietingDown() || jenkinsInstance.isTerminating()) {
            Log("Not provisioning nodes, Jenkins instance is terminating or quieting down");
            return Collections.emptyList();
        }

        final AnkaCloudSlaveTemplate t = getTemplate(label);
        Log("Attempting to provision slave from template " + t + " needed by excess workload of " + excessWorkload + " units of label '" + label + "'");
        if (label == null || t == null) {
            Log("can't start an on demand instance without a label");
            return Collections.emptyList();
        }
        try {
            int number = Math.max(excessWorkload / t.getNumberOfExecutors(), 1);
            try {
                int cloudCapacity = getCloudCapacity();
                this.nodeNumLock.lock();
                if (cloudCapacity > 0 || t.getInstanceCapacity() > 0) {
                    NodeCountResponse nodeCount = getNumOfRunningNodesPerLabel(label);
                    if (cloudCapacity > 0) {
                        int allowedCloudCapacity = cloudCapacity - nodeCount.numNodes;
                        if (allowedCloudCapacity <= 0) {
                            Log("Skipping provisioning for label '%s': cloud capacity reached (%d/%d active nodes)",
                                    label, nodeCount.numNodes, cloudCapacity);
                            return plannedNodes;
                        }
                        if (number > allowedCloudCapacity) {
                            number = allowedCloudCapacity;
                        }
                    }
                    if (t.getInstanceCapacity() > 0) {
                        int allowedTemplateCapacity = t.getInstanceCapacity() - nodeCount.numNodesPerLabel;
                        if (allowedTemplateCapacity <= 0) {
                            Log("Skipping provisioning for label '%s': template capacity reached (%d/%d active nodes for template '%s')",
                                    label, nodeCount.numNodesPerLabel, t.getInstanceCapacity(), t.getDisplayName());
                            return plannedNodes;
                        }
                        if (number > allowedTemplateCapacity) {
                            number = allowedTemplateCapacity;
                        }
                    }
                }
                // Account for nodes we have already started but not yet handed to Jenkins as live
                // executors (still booting/connecting). Without this a demand spike re-enters
                // provision() every cycle -- via FastProvisioning's suggestReviewNow -- and starts
                // duplicate VMs that never run a job.
                int inProgress = countInstancesInProgress(t);
                if (inProgress > 0) {
                    if (number > inProgress) {
                        Log("Reducing provision request for label '%s' from %d to %d; %d node(s) already in progress",
                                label, number, number - inProgress, inProgress);
                        number -= inProgress;
                    } else {
                        Log("Not provisioning additional nodes for label '%s'; %d node(s) already in progress cover demand",
                                label, inProgress);
                        return plannedNodes;
                    }
                }
                final List<AbstractAnkaSlave> slaves = createNewSlaves(t, number);

                if (slaves.isEmpty()) {
                    Log("Can't raise nodes for " + t);
                    return Collections.emptyList();
                }

                for (final AbstractAnkaSlave slave : slaves) {
                    if (slave == null) {
                        Log("Can't raise node for " + t);
                        continue;
                    }

                    plannedNodes.add(AnkaPlannedNodeCreator.createPlannedNode(this, t, slave));
                }
                return plannedNodes;
            } finally {
                this.nodeNumLock.unlock();
            }
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private List<AbstractAnkaSlave> createNewSlaves(AnkaCloudSlaveTemplate template, int number) throws AnkaMgmtException, IOException, Descriptor.FormException {
        if (durabilityMode == null || durabilityMode.equalsIgnoreCase(DurabilityMode.Durable)) {
            return createNewDurableSlaves(template, number);
        } else {
            return createNewLightWeightSlaves(template, number);
        }
    }

    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "Broad catch ensures the finally block cleans up the started VM/node on any failure during slave creation.")
    private List<AbstractAnkaSlave> createNewDurableSlaves(AnkaCloudSlaveTemplate template, int number) throws AnkaMgmtException, IOException, Descriptor.FormException {
        List<AbstractAnkaSlave> newSlaves = new ArrayList<>();
        for (int i = 0; i < number; i++) {
            String nodeName = AnkaOnDemandSlave.generateName(template);
            String startUpScript = AnkaOnDemandSlave.createStartUpScript(template, nodeName);

            AnkaOnDemandSlave slave = null;
            String newInstanceId = null;
            try {
                String groupId = template.resolveGroupIdForStart();
                newInstanceId = ankaAPI.startVM(template.getMasterVmId(), template.getTag(), startUpScript, groupId, template.getPriority(), nodeName, AnkaOnDemandSlave.getJenkinsNodeLink(nodeName), template.getVcpu(), template.getVram(), template.getDisk());
                AnkaLauncher launcher = new AnkaLauncher(this, template, newInstanceId, this.launchTimeout, this.maxLaunchRetries, this.launchRetryWaitTime, this.sshLaunchDelaySeconds, this.vmIPAssignWaitSeconds, this.vmIPAssignRetries);
                slave = new AnkaOnDemandSlave(this, nodeName, template.getDescription(), template.getRemoteFS(), template.getNumberOfExecutors(), template.getMode(), template.getLabelString(), launcher, template.getNodeProperties(), template, newInstanceId);
                newSlaves.add(slave);
                Jenkins.get().addNode(slave); // add our node as early as possible to avoid zombies
            } catch (Exception e) {
                Log("Failed to create durable slave for label '%s': %s", template.getLabel(), e.toString());
                e.printStackTrace();
            } finally {
                // insurance that our node is in the jenkins loop
                if (slave == null) {
                    Log("Failed to create Node " + nodeName + ". terminating " + newInstanceId);
                    terminateVMInstance(newInstanceId);
                } else {
                    Node nodeFromJenkins = Jenkins.get().getNode(nodeName);
                    if (nodeFromJenkins == null) { // shouldn't happen
                        Log("Node " + slave.getNodeName() + " is not attached to jenkins... terminating");
                        slave.terminate(); // but if it does, then terminate
                    }
                }
            }
        }
        return newSlaves;

    }

    private List<AbstractAnkaSlave> createNewLightWeightSlaves(AnkaCloudSlaveTemplate template, int number) throws AnkaMgmtException, IOException, Descriptor.FormException {
        List<AbstractAnkaSlave> newSlaves = new ArrayList<>();
        for (int i = 0; i < number; i++) {
            String nodeName = AnkaOnDemandSlave.generateName(template);
            String startUpScript = AnkaOnDemandSlave.createStartUpScript(template, nodeName);

            AnkaOnDemandSlave slave = null;
            String newInstanceId = null;
            try {
                String groupId = template.resolveGroupIdForStart();
                newInstanceId = ankaAPI.startVM(template.getMasterVmId(), template.getTag(), startUpScript, groupId, template.getPriority(), nodeName, AnkaOnDemandSlave.getJenkinsNodeLink(nodeName), template.getVcpu(), template.getVram(), template.getDisk());
                AnkaLauncher launcher = new AnkaLauncher(this, template, newInstanceId, this.launchTimeout, this.maxLaunchRetries, this.launchRetryWaitTime, this.sshLaunchDelaySeconds, this.vmIPAssignWaitSeconds, this.vmIPAssignRetries);
                slave = new AnkaOnDemandSlave(this, nodeName, template.getDescription(), template.getRemoteFS(), template.getNumberOfExecutors(), template.getMode(), template.getLabelString(), launcher, template.getNodeProperties(), template, newInstanceId);
                newSlaves.add(slave);
            } finally {
                if (slave == null) {
                    Log("Failed to create Node " + nodeName + ". terminating " + newInstanceId);
                    terminateVMInstance(newInstanceId);
                }
            }
        }
        return newSlaves;
    }

    private boolean doesLabelMatch(final Label label, final AnkaCloudSlaveTemplate t) {
        if (t.getMode() == Node.Mode.NORMAL) {
            return (label == null || label.matches(t.getLabelSet()));
        } else if (t.getMode() == Node.Mode.EXCLUSIVE) {
            return (label != null && label.matches(t.getLabelSet()));
        }
        return false;
    }

    public AnkaCloudSlaveTemplate getTemplate(final Label label) {

        for (AnkaCloudSlaveTemplate t : this.templates) {
            if (this.doesLabelMatch(label, t)) {
                return t;
            }
        }

        for (AnkaCloudSlaveTemplate t : this.getDynamicTemplates()) {
            if (this.doesLabelMatch(label, t)) {
                return t;
            }
        }

        return null;
    }

    public boolean hasMasterVm(String templateId) {
        for (AnkaVmTemplate t : this.listVmTemplates()) {
            if (t.getId().equals(templateId)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean canProvision(CloudState state) {
        Label label = state.getLabel();
        AnkaCloudSlaveTemplate template = getTemplate(label);
        if (template == null) {
            return false;
        }
        int cloudCapacity = getCloudCapacityWithoutController();
        if (template.getInstanceCapacity() > 0 || cloudCapacity >= 0) {
            NodeCountResponse countResponse = getNumOfRunningNodesPerLabel(label);
            if (cloudCapacity >= 0 && countResponse.numNodes >= cloudCapacity) {
                Log("Cannot provision label '%s': cloud capacity reached (%d/%d active nodes)", label, countResponse.numNodes, cloudCapacity);
                return false;
            }
            if (template.getInstanceCapacity() > 0 && countResponse.numNodesPerLabel >= template.getInstanceCapacity()) {
                Log("Cannot provision label '%s': template capacity reached (%d/%d active nodes for template '%s')",
                        label, countResponse.numNodesPerLabel, template.getInstanceCapacity(), template.getDisplayName());
                return false;
            }
        }
        return true;
    }

    public AnkaAPI getAnkaApi() {
        return ankaAPI;
    }

    public boolean isOnline() {
        try {
            AnkaCloudStatus status = ankaAPI.getStatus();
            return status.getStatus().equalsIgnoreCase("running");
        } catch (AnkaMgmtException e) {
            return false;
        }
    }

    public Boolean isPushSupported() {
        try {
            this.getAnkaApi().getImageRequests();
            return true;
        } catch (AnkaNotFoundException e) {
            return false;
        } catch (AnkaMgmtException e) {
            e.printStackTrace();
            return false;
        }
    }

    public void removeDynamicTemplate(AbstractSlaveTemplate template) {
        // This can be called multiple times upon termination
        this.dynamicTemplates.remove(template);  // Fails silently
    }

    public void addDynamicTemplate(DynamicSlaveTemplate template) {
        this.dynamicTemplates.add(template);
    }

    public void saveImage(AbstractAnkaSlave node) throws AnkaMgmtException {
        ImageSaver.saveImage(this, node);
    }

    public void updateInstance(String vmId, String name, String jenkinsNodeLink, String jobIdentifier, String jobUrl)
            throws AnkaMgmtException {
        ankaAPI.updateInstance(vmId, name, jenkinsNodeLink, jobIdentifier, jobUrl);
    }

    public void terminateVMInstance(String id) throws AnkaMgmtException {
        AbstractAnkaSlave node = null;
        for (AbstractAnkaSlave ankaNode : NodeIterator.nodes(AbstractAnkaSlave.class)) {
            if (ankaNode.getInstanceId().equalsIgnoreCase(id)) {
                node = ankaNode;
            }
        }
        terminateVMInstance(id, node);
    }

    public void terminateVMInstance(String id, AbstractAnkaSlave node) throws AnkaMgmtException {
        AnkaVmInstance ankaVmInstance = ankaAPI.showInstance(id);

        ImageSaver.deleteRequest(node);

        if (ankaVmInstance == null || ankaVmInstance.isTerminatingOrTerminated()) {
            Log("VM instance " + id + " is already terminated or terminating");
            return;
        }

        if (ankaAPI.terminateInstance(id)) {
            Log("Termination request for VM instance " + id + " accepted");
        } else {
            Log("Termination request for VM instance " + id + " was not accepted");
            throw new AnkaMgmtException("Failed to terminate VM instance " + id);
        }
    }

    public AnkaVmInstance showInstance(String id) throws AnkaMgmtException {
        return ankaAPI.showInstance(id);
    }

    public int getVmPollTime() {
        return this.vmPollTime;
    }

    @DataBoundSetter
    public void setVmPollTime(int milliseconds) {
        vmPollTime = milliseconds;
    }

    public Set<String> getExistingTemplateIds() {
        Set<String> l = new HashSet<String>();
        for (AnkaCloudSlaveTemplate t : this.templates) {
            String id = t.getMasterVmId();
            if (id != null) {
                l.add(id);
            }

            id = t.getTemplateId();
            if (id != null) {
                l.add(id);
            }
        }
        return l;
    }

    public Set<String> getExistingGroupIds() {
        Set<String> l = new HashSet<String>();
        for (AnkaCloudSlaveTemplate t : this.templates) {
            String id = t.getGroup();
            if (id != null) {
                l.add(id);
            }
        }
        return l;
    }

    public Set<String> getExistingTags() {
        Set<String> l = new HashSet<String>();
        for (AnkaCloudSlaveTemplate t : this.templates) {
            String id = t.getTag();
            if (id != null) {
                l.add(id);
            }

            id = t.getPushTag();
            if (id != null) {
                l.add(id);
            }
        }
        return l;
    }

    @Extension
    public static final class DescriptorImpl extends Descriptor<Cloud> {

        @Override
        public String getDisplayName() {
            return "Anka Build Cloud Plugin";
        }

        @RequirePOST
        public ListBoxModel doFillCredentialsIdItems(@AncestorInPath ItemGroup context, @QueryParameter String credentialsId) {
            if (!(context instanceof AccessControlled ? (AccessControlled) context : Jenkins.get()).hasPermission(Computer.CONFIGURE)) {
                return new ListBoxModel();
            }

            ListBoxModel listBox = new ListBoxModel();
            listBox.add("None", "");

            CredentialsProvider.lookupCredentialsInItemGroup(
                    CertCredentials.class,
                    Jenkins.get(),
                    null,
                    null
            ).forEach(c -> listBox.add(formatControllerCredentialLabel(c), c.getId()));

            CredentialsProvider.lookupCredentialsInItemGroup(
                    AnkaUakTapCredentials.class,
                    Jenkins.get(),
                    null,
                    null
            ).forEach(c -> listBox.add(formatControllerCredentialLabel(c), c.getId()));

            addSelectedCredentialIfMissing(listBox, credentialsId);

            return listBox;
        }

        private static void addSelectedCredentialIfMissing(ListBoxModel listBox, String credentialsId) {
            if (Util.fixEmptyAndTrim(credentialsId) == null) {
                return;
            }
            if (listBox.stream().anyMatch(option -> credentialsId.equals(option.value))) {
                return;
            }

            lookupControllerAuthCredentials().stream()
                    .filter(c -> credentialsId.equals(c.getId()))
                    .findFirst()
                    .ifPresent(c -> listBox.add(formatControllerCredentialLabel(c), credentialsId));
        }

        private static List<IdCredentials> lookupControllerAuthCredentials() {
            List<IdCredentials> credentials = new ArrayList<>();
            CredentialsProvider.lookupCredentialsInItemGroup(
                    CertCredentials.class,
                    Jenkins.get(),
                    null,
                    null
            ).forEach(credentials::add);
            CredentialsProvider.lookupCredentialsInItemGroup(
                    AnkaUakTapCredentials.class,
                    Jenkins.get(),
                    null,
                    null
            ).forEach(credentials::add);
            CredentialsProvider.lookupCredentialsInItemGroup(
                    StringCredentialsImpl.class,
                    Jenkins.get(),
                    null,
                    null
            ).forEach(credentials::add);
            CredentialsProvider.lookupCredentialsInItemGroup(
                    StandardUsernamePasswordCredentials.class,
                    Jenkins.get(),
                    null,
                    null
            ).forEach(credentials::add);
            return credentials;
        }

        private static String formatControllerCredentialLabel(Credentials credential) {
            if (credential instanceof CertCredentials certCredentials) {
                return "mTLS: " + AnkaCredentialNaming.displayLabel(certCredentials.getName(), "Certificate Authentication");
            }
            if (credential instanceof AnkaUakTapCredentials uakTapCredentials) {
                return "UAK/TAP: " + uakTapCredentials.getDescription() + " (" + uakTapCredentials.getUsername() + ")";
            }
            if (credential instanceof StringCredentialsImpl stringCredentials) {
                String descriptionSuffix = Util.fixEmptyAndTrim(stringCredentials.getDescription()) != null
                        ? " (" + stringCredentials.getDescription() + ")"
                        : "";
                return "Secret text (legacy): " + stringCredentials.getId() + descriptionSuffix;
            }
            if (credential instanceof StandardUsernamePasswordCredentials userPassCredentials) {
                return "Username/password (legacy): "
                        + userPassCredentials.getUsername()
                        + " ("
                        + userPassCredentials.getId()
                        + ")";
            }
            if (credential instanceof IdCredentials idCredentials) {
                return idCredentials.getId();
            }
            return credential.getClass().getSimpleName();
        }

        @RequirePOST
        public ListBoxModel doFillRootCaCredentialsIdItems(@AncestorInPath ItemGroup context) {
            if (!(context instanceof AccessControlled ? (AccessControlled) context : Jenkins.get()).hasPermission(Computer.CONFIGURE)) {
                return new ListBoxModel();
            }

            ListBoxModel listBox = new ListBoxModel();
            listBox.add("None", "");

            CredentialsProvider.lookupCredentialsInItemGroup(
                    StringCredentials.class,
                    Jenkins.get(),
                    null,
                    null
            ).forEach(c -> {
                String labelSuffix = !c.getDescription().isEmpty()
                        ? " (" + c.getDescription() + ")" : "";
                listBox.add("Secret text: " + c.getId() + labelSuffix, c.getId());
            });

            return listBox;
        }

        @RequirePOST
        public ListBoxModel doFillLabelsApiTokenCredentialsIdItems(@AncestorInPath ItemGroup context) {
            if (!(context instanceof AccessControlled ? (AccessControlled) context : Jenkins.get()).hasPermission(Computer.CONFIGURE)) {
                return new ListBoxModel();
            }

            ListBoxModel listBox = new ListBoxModel();
            listBox.add("None", "");

            CredentialsProvider.lookupCredentialsInItemGroup(
                    AnkaLabelsApiTokenCredentials.class,
                    Jenkins.get(),
                    null,
                    null
            ).forEach(c -> {
                String labelSuffix = !c.getDescription().isEmpty()
                        ? " (" + c.getDescription() + ")" : "";
                listBox.add("Labels API token: " + c.getId() + labelSuffix, c.getId());
            });

            return listBox;
        }
    }
}
