package com.veertu.ankaMgmtSdk;

import com.veertu.ankaMgmtSdk.exceptions.AnkaMgmtException;
import com.veertu.plugin.anka.RunOnceCloudRetentionStrategy;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

public class AnkaAPI {
    private static final Logger LOGGER = Logger.getLogger(RunOnceCloudRetentionStrategy.class.getName());
    private static final long instancesCacheTime = 7;
    private static final long capacityCacheTime = 20;
    private final transient Object capacityLock = new Object();
    private AnkaMgmtCommunicator communicator;
    private transient Map<String, AnkaVmInstance> instances = new HashMap<>();
    private transient long instancesLastCached;
    private final transient AtomicLong instancesCacheVersion = new AtomicLong();
    private transient int cloudCapacity;
    private transient long cloudCapacityLastCached;

    public AnkaAPI(List<String> mgmtURLS, boolean skipTLSVerification, String rootCA) {
        this.communicator = new AnkaMgmtCommunicator(mgmtURLS, skipTLSVerification, rootCA);
    }

    public AnkaAPI(List<String> mgmtURLS, boolean skipTLSVerification, String client, String key, AuthType authType, String rootCA) {
        switch (authType) {
            case CERTIFICATE:
                this.communicator = new AnkaMgmtClientCertAuthCommunicator(mgmtURLS, skipTLSVerification, client, key, rootCA);
                break;
            case OPENID_CONNECT:
                this.communicator = new AnkaMgmtOpenIdCommunicator(mgmtURLS, skipTLSVerification, client, key, rootCA);
                break;
        }
    }

    public AnkaAPI(List<String> mgmtURLS, boolean skipTLSVerification, String rootCA, String id, String uakKeyPEM) {
        this.communicator = new AnkaMgmtUakCommunicator(mgmtURLS, skipTLSVerification, rootCA, id, uakKeyPEM);
    }

    // Test seam: inject a communicator directly so the cache-refresh behaviour can be exercised
    // without a live controller.
    AnkaAPI(AnkaMgmtCommunicator communicator) {
        this.communicator = communicator;
    }

    public void setMaxConnections(int maxConnections) {
        this.communicator.setMaxConections(maxConnections);
    }

    public void setConnectionKeepAliveSeconds(int seconds) {
        this.communicator.setConnectionKeepAliveSeconds(seconds);
    }

    public void setApiAuthLogContext(String apiAuthLogContext) {
        this.communicator.setApiAuthLogContext(apiAuthLogContext);
    }

    public void setCloudName(String cloudName) {
        this.communicator.setCloudName(cloudName);
    }

    public List<AnkaVmTemplate> listTemplates() throws AnkaMgmtException {
        return communicator.listTemplates();
    }

    public List<String> listTemplateTags(String masterVmId) throws AnkaMgmtException {
        return communicator.getTemplateTags(masterVmId);
    }

    public List<NodeGroup> getNodeGroups() throws AnkaMgmtException {
        return communicator.getNodeGroups();
    }

    public void revertLatestTag(String templateID) throws AnkaMgmtException {
        communicator.revertRegistryVM(templateID);
    }

    public List<JSONObject> getImageRequests() throws AnkaMgmtException {
        return communicator.getImageRequests();

    }

    public String getSaveImageStatus(String reqId) throws AnkaMgmtException {
        return communicator.getSaveImageStatus(reqId);
    }

    public AnkaCloudStatus getStatus() throws AnkaMgmtException {
        return communicator.status();
    }

    @SuppressFBWarnings(value = "NM_CONFUSING",
            justification = "startVM is the long-standing public SDK method name; renaming would break the plugin API.")
    public String startVM(String templateId, String tag, String nameTemplate, String startUpScript, String groupId, int priority, String name, String externalId, int vcpu, int vram) throws AnkaMgmtException {
        return startVM(templateId, tag, nameTemplate, startUpScript, groupId, priority, name, externalId, vcpu, vram, 0);
    }

    @SuppressFBWarnings(value = "NM_CONFUSING",
            justification = "startVM is the long-standing public SDK method name; renaming would break the plugin API.")
    public String startVM(String templateId, String tag, String nameTemplate, String startUpScript, String groupId, int priority, String name, String externalId, int vcpu, int vram, int disk) throws AnkaMgmtException {
        String id = communicator.startVm(templateId, tag, nameTemplate, startUpScript, groupId, priority, name, externalId, vcpu, vram, disk);
        invalidateCache();
        return id;
    }

    public String startVM(String templateId, String tag, String startUpScript, String groupId, int priority, String name, String externalId, int vcpu, int vram) throws AnkaMgmtException {
        return startVM(templateId, tag, startUpScript, groupId, priority, name, externalId, vcpu, vram, 0);
    }

    public String startVM(String templateId, String tag, String startUpScript, String groupId, int priority, String name, String externalId, int vcpu, int vram, int disk) throws AnkaMgmtException {
        String id = communicator.startVm(templateId, tag, "$template_name-$node_name-$ts", startUpScript, groupId, priority, name, externalId, vcpu, vram, disk);
        invalidateCache();
        return id;
    }

    public boolean terminateInstance(String vmId) throws AnkaMgmtException {
        LOGGER.info(AnkaSdkLog.prefix("Sending termination request to instance: " + vmId));
        boolean result = communicator.terminateVm(vmId);
        invalidateCache();
        return result;
    }

    public AnkaVmInstance showInstance(String vmId) throws AnkaMgmtException {
        getNewData();
        synchronized (this) {
            AnkaVmInstance instance = instances.get(vmId);
            if (instance != null) {
                return instance;
            }
        }
        // The TTL cache can be up to instancesCacheTime old, so a VM that startVM()
        // just created may be missing from a snapshot taken before it existed.
        // Remember which cache generation produced this miss so concurrent callers coalesce
        // onto one forced refresh instead of each issuing their own list().
        long cacheVersionAtMiss = instancesCacheVersion.get();
        synchronized (this) {
            if (instancesCacheVersion.get() == cacheVersionAtMiss) {
                cacheInstances(this.listVms());
            }
            return instances.get(vmId);
        }
    }

    public List<AnkaVmInstance> listVms() throws AnkaMgmtException {
        return this.communicator.list();
    }

    public void cacheInstances(List<AnkaVmInstance> instances) {
        Map<String, AnkaVmInstance> cacheMap = new HashMap<>(instances.size());
        for (AnkaVmInstance instance : instances) {
            cacheMap.put(instance.id, instance);
        }
        synchronized (this) {
            instancesLastCached = System.currentTimeMillis();
            instancesCacheVersion.incrementAndGet();
            this.instances = cacheMap;
        }
    }

    private void getNewData() throws AnkaMgmtException {
        synchronized (this) {
            if (instances == null || isCacheStale()) {
                List<AnkaVmInstance> ankaVmInstances = this.listVms();
                cacheInstances(ankaVmInstances);
            }
        }
    }

    private void invalidateCache() {
        synchronized (this) {
            this.instancesLastCached = 0;
            instancesCacheVersion.incrementAndGet();
        }
    }

    private boolean isCacheStale() {
        long currentTimeMillis = System.currentTimeMillis();
        long diffMillis = currentTimeMillis - instancesLastCached;
        long staleTimeout = TimeUnit.SECONDS.toMillis(instancesCacheTime);
        return diffMillis > staleTimeout;
    }

    public int getCloudCapacity() throws AnkaMgmtException {
        synchronized (capacityLock) {
            long currentTimeMillis = System.currentTimeMillis();
            long diffMillis = currentTimeMillis - cloudCapacityLastCached;
            long staleTimeout = TimeUnit.SECONDS.toMillis(capacityCacheTime);
            if (cloudCapacity == 0 || diffMillis > staleTimeout) {
                List<AnkaNode> nodes = communicator.getNodes();
                int countCapacity = 0;
                for (AnkaNode node : nodes) {
                    if (node != null && node.isActive()) {
                        if (node.hasQuantityBasedCapacity()) {
                            countCapacity += node.getCapacity();
                        } else {
                            countCapacity += (node.getCapacity() / 2); // guess real capacity
                        }
                    }
                }
                cloudCapacity = countCapacity;
                cloudCapacityLastCached = currentTimeMillis;
            }
        }
        return cloudCapacity;
    }

    public void updateInstance(String vmId, String name, String jenkinsNodeLink, String jobIdentifier, String jobUrl)
            throws AnkaMgmtException {
        communicator.updateVM(vmId, name, jenkinsNodeLink, jobIdentifier, jobUrl);
    }

    public String saveImage(String instanceId, String targetVMId, String tagToPush,
                            String description, Boolean suspend,
                            String shutdownScript, boolean deleteLatest, String latestTag,
                            boolean doSuspendTest) throws AnkaMgmtException {
        return communicator.saveImage(instanceId, targetVMId, null, tagToPush, description, suspend,
                shutdownScript, deleteLatest, latestTag, doSuspendTest);
    }
}
