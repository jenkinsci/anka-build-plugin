package com.veertu.ankaMgmtSdk;

import com.veertu.RoundRobin;
import com.veertu.ankaMgmtSdk.exceptions.*;
import com.veertu.plugin.anka.AnkaMgmtCloud;
import com.veertu.plugin.anka.MetadataKeys;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.ProxyConfiguration;
import hudson.util.Secret;
import jenkins.model.Jenkins;
import org.apache.http.HttpEntity;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.config.RequestConfig.Builder;
import org.apache.http.client.methods.*;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.apache.http.conn.HttpHostConnectException;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.conn.ssl.TrustAllStrategy;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.ssl.SSLContextBuilder;
import org.apache.http.ssl.TrustStrategy;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.apache.http.conn.ssl.SSLConnectionSocketFactory.getDefaultHostnameVerifier;

public class AnkaMgmtCommunicator {

    private static final int MinMaxConnections = 5;
    protected static final int timeout = 30000;
    protected static final int maxRetries = 10;
    protected URL mgmtUrl;
    protected boolean skipTLSVerification;
    protected String rootCA;
    protected transient RoundRobin roundRobin;
    protected int maxConnections = 50;
    protected CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
    protected int connectionKeepAliveSeconds = 120;
    protected transient CloseableHttpClient httpClient;
    /** Runtime-only label for error logs; not a secret and not persisted. */
    protected transient String apiAuthLogContext;
    /** Runtime-only name of the Anka cloud this communicator serves; used to attribute logs. */
    protected transient String cloudName;

    public AnkaMgmtCommunicator(String url) {
        try {
            URL tmpUrl = new URL(url);
            URIBuilder b = new URIBuilder();
            b.setScheme(tmpUrl.getProtocol());
            b.setHost(tmpUrl.getHost());
            b.setPort(tmpUrl.getPort());
            mgmtUrl = b.build().toURL();

        } catch (IOException | URISyntaxException e) {

            e.printStackTrace();
        }
    }

    public AnkaMgmtCommunicator(String mgmtURL, boolean skipTLSVerification) {
        this(mgmtURL);
        this.skipTLSVerification = skipTLSVerification;
    }

    public AnkaMgmtCommunicator(String mgmtUrl, String rootCA) {
        this(mgmtUrl);
        this.rootCA = rootCA;
    }

    public AnkaMgmtCommunicator(String mgmtUrl, boolean skipTLSVerification, String rootCA) {
        this(mgmtUrl);
        this.skipTLSVerification = skipTLSVerification;
        this.rootCA = rootCA;
    }

    public AnkaMgmtCommunicator(List<String> mgmtURLS, boolean skipTLSVerification, String rootCA) {
        this.roundRobin = new RoundRobin(mgmtURLS);
        this.skipTLSVerification = skipTLSVerification;
        this.rootCA = rootCA;
    }

    public int getMaxConections() {
        return maxConnections;
    }

    public void setMaxConections(int maxConections) {
        if (maxConections == 0) { // probably a misconfig
            maxConections = MinMaxConnections;
        }
        this.maxConnections = maxConections;
    }

    public int getConnectionKeepAliveSeconds() {
        return connectionKeepAliveSeconds;
    }

    public void setConnectionKeepAliveSeconds(int connectionKeepAliveSeconds) {
        this.connectionKeepAliveSeconds = connectionKeepAliveSeconds;
    }

    public void setApiAuthLogContext(String apiAuthLogContext) {
        this.apiAuthLogContext = apiAuthLogContext;
    }

    public void setCloudName(String cloudName) {
        this.cloudName = cloudName;
    }

    protected boolean controllerUsesHttps() {
        if (mgmtUrl != null) {
            return "https".equalsIgnoreCase(mgmtUrl.getProtocol());
        }
        if (roundRobin != null) {
            return roundRobin.anyEndpointUsesHttps();
        }
        return false;
    }

    protected void logException(Throwable exception) {
        if (apiAuthLogContext != null && !apiAuthLogContext.isEmpty()) {
            AnkaMgmtCloud.Log(
                    "%s: Got exception using credential: %s: %s %s",
                    AnkaSdkLog.cloudLabel(cloudName),
                    apiAuthLogContext,
                    exception.getClass().getName(),
                    exception.getMessage());
            return;
        }
        AnkaMgmtCloud.Log("%s: Got exception: %s %s",
                AnkaSdkLog.cloudLabel(cloudName),
                exception.getClass().getName(),
                exception.getMessage());
    }

    public List<AnkaVmTemplate> listTemplates() throws AnkaMgmtException {
        List<AnkaVmTemplate> templates = new ArrayList<AnkaVmTemplate>();
        String url = "/api/v1/registry/vm";
        try {
            JSONObject jsonResponse = this.doRequest(RequestMethod.GET, url);
            String logicalResult = jsonResponse.getString("status");
            if (logicalResult.equals("OK")) {
                JSONArray vmsJson = jsonResponse.getJSONArray("body");
                for (Object j : vmsJson) {
                    JSONObject jsonObj = (JSONObject) j;
                    String vmId = jsonObj.getString("id");
                    String name = jsonObj.getString("name");
                    AnkaVmTemplate vm = new AnkaVmTemplate(vmId, name);
                    templates.add(vm);
                }
            }
        } catch (IOException e) {
            return templates;
        }
        return templates;
    }

    public List<String> getTemplateTags(String templateId) throws AnkaMgmtException {
        List<String> tags = new ArrayList<String>();
        String url = String.format("/api/v1/registry/vm?id=%s", templateId);
        try {
            JSONObject jsonResponse = this.doRequest(RequestMethod.GET, url);
            String logicalResult = jsonResponse.getString("status");
            if (logicalResult.equals("OK")) {
                JSONObject templateVm = jsonResponse.getJSONObject("body");
                JSONArray vmsJson = templateVm.getJSONArray("versions");
                for (Object j : vmsJson) {
                    JSONObject jsonObj = (JSONObject) j;
                    String tag = jsonObj.getString("tag");
                    tags.add(tag);
                }
            }
        } catch (IOException e) {
            AnkaMgmtCloud.Log("Exception trying to access: '%s'", url);
        } catch (org.json.JSONException e) {
            AnkaMgmtCloud.Log("Exception trying to parse response: '%s'", url);
        }
        return tags;
    }

    public List<NodeGroup> getNodeGroups() throws AnkaMgmtException {
        List<NodeGroup> groups = new ArrayList<>();
        String url = "/api/v1/group";
        try {
            JSONObject jsonResponse = this.doRequest(RequestMethod.GET, url);
            String logicalResponse = jsonResponse.getString("status");
            if (logicalResponse.equals("OK")) {
                JSONArray groupsJson = jsonResponse.getJSONArray("body");
                for (int i = 0; i < groupsJson.length(); i++) {
                    JSONObject groupJsonObject = groupsJson.getJSONObject(i);
                    NodeGroup nodeGroup = new NodeGroup(groupJsonObject);
                    groups.add(nodeGroup);
                }
            } else {
                throw new AnkaMgmtException(jsonResponse.getString("message"));
            }
        } catch (IOException e) {
            e.printStackTrace();
            throw new AnkaMgmtException(e);
        } catch (JSONException e) {
            // Do not return an empty list — callers must distinguish API/parse failure from "no groups"
            throw new AnkaMgmtException(e);
        }
        return groups;
    }

    public String startVm(String templateId, String tag, String nameTemplate, String startUpScript, String groupId,
                          int priority, String name, String externalId, int vcpu, int vram) throws AnkaMgmtException {
        return startVm(templateId, tag, nameTemplate, startUpScript, groupId, priority, name, externalId, vcpu, vram, 0);
    }

    public String startVm(String templateId, String tag, String nameTemplate, String startUpScript, String groupId,
                          int priority, String name, String externalId, int vcpu, int vram, int disk) throws AnkaMgmtException {
        String url = "/api/v1/vm";
        JSONObject jsonObject = new JSONObject();
        jsonObject.put("vmid", templateId);
        if (tag != null)
            jsonObject.put("tag", tag);
        if (nameTemplate != null)
            jsonObject.put("name_template", nameTemplate);
        if (startUpScript != null) {
            String b64Script = Base64.getEncoder().encodeToString(startUpScript.getBytes(StandardCharsets.UTF_8));
            jsonObject.put("startup_script", b64Script);
        }
        if (groupId != null) {
            jsonObject.put("group_id", groupId);
        }
        if (priority > 0) {
            jsonObject.put("priority", priority);
        }
        if (name != null) {
            jsonObject.put("name", name);
        }
        if (externalId != null) {
            jsonObject.put("external_id", externalId);
        }
        if (vcpu > 0) {
            jsonObject.put("vcpu", vcpu);
        }
        if (vram > 0) {
            jsonObject.put("vram", vram);
        }
        if (disk > 0) {
            JSONObject diskObject = new JSONObject();
            diskObject.put("size", disk + "G");
            diskObject.put("skip_container_resize", false);
            jsonObject.put("disk", diskObject);
        }
        JSONObject jsonResponse = null;
        try {
            jsonResponse = this.doRequest(RequestMethod.POST, url, jsonObject);
        } catch (IOException e) {
            e.printStackTrace();
            return null;
        }
        String logicalResult = jsonResponse.getString("status");
        if (logicalResult.equals("OK")) {
            JSONArray uuidsJson = jsonResponse.getJSONArray("body");
            if (uuidsJson.length() >= 1) {
                return uuidsJson.getString(0);
            }
        }
        if (tag != null && !tag.isEmpty()) {
            String message = jsonResponse.getString("message");
            if (message.equals("No such tag " + tag)) {
                AnkaMgmtCloud.Log("Tag " + tag + " not found. starting vm with latest tag");
                return startVm(templateId, null, nameTemplate, startUpScript, groupId, priority, name, externalId, vcpu, vram, disk);
            }
        }

        throw new AnkaMgmtException(jsonResponse.getString("message"));
    }

    public AnkaVmInstance showVm(String sessionId) throws AnkaMgmtException {
        String url = String.format("/api/v1/vm?id=%s", sessionId);
        try {
            JSONObject jsonResponse = this.doRequest(RequestMethod.GET, url);
            String logicalResult = jsonResponse.getString("status");
            if (logicalResult.equals("OK")) {
                JSONObject body = jsonResponse.getJSONObject("body");
                return new AnkaVmInstance(sessionId, body);
            }
            return null;
        } catch (IOException e) {
            e.printStackTrace();
            return null;
        }
    }

    public boolean terminateVm(String sessionId) throws AnkaMgmtException {
        String url = "/api/v1/vm";
        try {
            JSONObject jsonObject = new JSONObject();
            jsonObject.put("id", sessionId);
            JSONObject jsonResponse = this.doRequest(RequestMethod.DELETE, url, jsonObject);
            String logicalResult = jsonResponse.getString("status");
            return logicalResult.equals("OK");
        } catch (IOException e) {
            e.printStackTrace();
            return false;
        }
    }

    public List<AnkaVmInstance> list() throws AnkaMgmtException {
        List<AnkaVmInstance> vms = new ArrayList<>();
        String url = "/api/v1/vm";
        try {
            JSONObject jsonResponse = this.doRequest(RequestMethod.GET, url);
            String logicalResult = jsonResponse.getString("status");
            if (logicalResult.equals("OK")) {
                JSONArray vmsJson = jsonResponse.getJSONArray("body");
                for (int i = 0; i < vmsJson.length(); i++) {
                    JSONObject vmJson = vmsJson.getJSONObject(i);
                    String instanceId = vmJson.getString("instance_id");
                    JSONObject vm = vmJson.getJSONObject("vm");
                    vm.put("instance_id", instanceId);
                    vm.put("cr_time", vm.getString("cr_time"));
                    AnkaVmInstance ankaVmInstance = AnkaVmInstance.makeAnkaVmSessionFromJson(vmJson);
                    vms.add(ankaVmInstance);
                }
            }
            return vms;
        } catch (IOException e) {
            return vms;
        }
    }

    public AnkaCloudStatus status() throws AnkaMgmtException {
        String url = "/api/v1/status";
        try {
            JSONObject jsonResponse = this.doRequest(RequestMethod.GET, url, 5000);
            String logicalResult = jsonResponse.getString("status");
            if (logicalResult.equals("OK")) {
                JSONObject statusJson = jsonResponse.getJSONObject("body");
                return AnkaCloudStatus.fromJson(statusJson);
            }
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    public String saveImage(String instanceId, String targetVMId, String newTemplateName, String tag,
                            String description, Boolean suspend, String shutdownScript, Boolean revertBeforePush,
                            String revertTag, Boolean doSuspendTest
    ) throws AnkaMgmtException {
        String url = "/api/v1/image";
        JSONObject jsonObject = new JSONObject();
        jsonObject.put("id", instanceId);
        if (targetVMId != null) {
            jsonObject.put("target_vm_id", targetVMId);
        }
        if (newTemplateName != null) {
            jsonObject.put("new_template_name", newTemplateName);
        }
        jsonObject.put("tag", tag);
        jsonObject.put("description", description);
        jsonObject.put("suspend", suspend);
        if (shutdownScript != null && !shutdownScript.isEmpty()) {
            String b64Script = Base64.getEncoder().encodeToString(shutdownScript.getBytes(StandardCharsets.UTF_8));
            jsonObject.put("script", b64Script);
        }
        if (revertBeforePush) {
            jsonObject.put("revert_before_push", true);
        }
        if (doSuspendTest) {
            jsonObject.put("do_suspend_sanity_test", true);
        }
        if (revertTag != null && !revertTag.isEmpty()) {
            jsonObject.put("revert_tag", revertTag);
        }
        JSONObject jsonResponse = null;
        try {
            jsonResponse = this.doRequest(RequestMethod.POST, url, jsonObject);
        } catch (IOException e) {
            e.printStackTrace();
        }
        if (jsonResponse == null) {
            throw new AnkaMgmtException("error sending save image request");
        }
        String logicalResult = jsonResponse.optString("status", "fail");
        if (!logicalResult.equals("OK")) {
            throw new AnkaMgmtException(jsonResponse.optString("message", "error saving image"));
        }

        JSONObject bd = jsonResponse.optJSONObject("body");
        return bd.optString("request_id", "");
    }

    public String getSaveImageStatus(String reqId) throws AnkaMgmtException {

        String url = String.format("/api/v1/image?id=%s", reqId);
        JSONObject jsonResponse = null;
        try {
            jsonResponse = this.doRequest(RequestMethod.GET, url);
        } catch (IOException e) {
            e.printStackTrace();
            throw new AnkaMgmtException("error sending save image status request");
        }
        if (jsonResponse == null)
            throw new AnkaMgmtException("error while trying to get save image status");

        String logicalResult = jsonResponse.optString("status", "fail");
        if (!logicalResult.equals("OK")) {
            throw new AnkaMgmtException(jsonResponse.optString("message", "error saving image"));
        }
        try {
            JSONObject bd = jsonResponse.getJSONObject("body");
            if (bd == null) {
                throw new SaveImageRequestIdMissingException(reqId);
            }
            String status = bd.getString("status");
            return status;
        } catch (JSONException e) {
            e.printStackTrace();
            throw new AnkaMgmtException(e.getMessage());
        }
    }

    public void revertRegistryVM(String templateID) throws AnkaMgmtException {
        String url = String.format("/api/v1/registry/revert?id=%s", templateID);
        JSONObject jsonResponse = null;
        try {
            jsonResponse = this.doRequest(RequestMethod.DELETE, url);
        } catch (IOException e) {
            throw new AnkaMgmtException(e);
        }
        String logicalResult = jsonResponse.optString("status", "fail");
        if (!logicalResult.equals("OK")) {
            throw new AnkaMgmtException(jsonResponse.optString("message", "error reverting template " + templateID));
        }

    }

    public List<JSONObject> getImageRequests() throws AnkaMgmtException {
        String url = "/api/v1/image";
        List<JSONObject> imageRequests = new ArrayList<>();
        JSONObject jsonResponse = null;
        try {
            jsonResponse = this.doRequest(RequestMethod.GET, url);

        } catch (AnkaMgmtException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ClientException) {
                throw new AnkaNotFoundException("not found");
            }
            throw e;
        } catch (IOException e) {
            throw new AnkaMgmtException(e);
        }
        String logicalResult = jsonResponse.optString("status", "fail");
        if (!logicalResult.equals("OK")) {
            throw new AnkaMgmtException(jsonResponse.optString("message", "could not get image requests"));
        }
        JSONArray jsonArray = jsonResponse.optJSONArray("body");
        for (int i = 0; i < jsonArray.length(); i++) {
            imageRequests.add(jsonArray.getJSONObject(i));
        }
        return imageRequests;
    }

    public void updateVM(String id, String name, String jenkinsNodeLink, String jobIdentifier, String jobUrl)
            throws AnkaMgmtException {
        String url = String.format("/api/v1/vm?id=%s", id);
        JSONObject jsonResponse = null;
        JSONObject jsonObject = new JSONObject();
        if (jenkinsNodeLink != null) {
            jsonObject.put("external_id", jenkinsNodeLink);
        }
        if (name != null) {
            jsonObject.put("name", name);
        }
        boolean hasJobIdentifier = jobIdentifier != null && !jobIdentifier.equals("");
        boolean hasJobUrl = jobUrl != null && !jobUrl.equals("");
        if (hasJobIdentifier || hasJobUrl) {
            HashMap<String, String> metaData = new HashMap<>();
            if (hasJobIdentifier) {
                metaData.put(MetadataKeys.JOB_IDENTIFIER, jobIdentifier);
            }
            if (hasJobUrl) {
                metaData.put(MetadataKeys.JOB_URL, jobUrl);
            }
            jsonObject.put("metadata", metaData);
        }
        try {
            jsonResponse = this.doRequest(RequestMethod.PUT, url, jsonObject);
        } catch (IOException e) {
            e.printStackTrace();
            throw new AnkaMgmtException(e);
        }
        String logicalResult = jsonResponse.getString("status");
        if (!logicalResult.equals("OK")) {
            throw new AnkaMgmtException(jsonResponse.optString("message"));
        }

    }

    public List<AnkaNode> getNodes() throws AnkaMgmtException {
        List<AnkaNode> nodes = new ArrayList<>();
        String url = "/api/v1/node";
        try {
            JSONObject jsonResponse = this.doRequest(RequestMethod.GET, url);
            String logicalResult = jsonResponse.getString("status");
            if (logicalResult.equals("OK")) {
                JSONArray vmsJson = jsonResponse.getJSONArray("body");
                for (int i = 0; i < vmsJson.length(); i++) {
                    JSONObject nodeJson = vmsJson.getJSONObject(i);
                    AnkaNode ankaNode = AnkaNode.fromJson(nodeJson);
                    nodes.add(ankaNode);
                }
            }
            return nodes;
        } catch (IOException e) {
            return nodes;
        }
    }

    protected void addHeaders(HttpRequestBase request) throws AnkaMgmtException, ClientException {
    }

    protected JSONObject doRequest(RequestMethod method, String path, JSONObject requestBody) throws IOException, AnkaMgmtException {
        return doRequest(method, path, requestBody, timeout);
    }

    private JSONObject doRequest(RequestMethod method, String url) throws IOException, AnkaMgmtException {
        return doRequest(method, url, null, timeout);
    }

    private JSONObject doRequest(RequestMethod method, String url, int reqTimeout) throws IOException, AnkaMgmtException {
        return doRequest(method, url, null, reqTimeout);
    }

    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION",
            justification = "Broad Exception catch is intentional to drive the bounded retry loop.")
    protected JSONObject doRequest(RequestMethod method, String path, JSONObject requestBody, int reqTimeout) throws IOException, AnkaMgmtException {
        int retry = 0;
        CloseableHttpResponse response = null;
        HttpRequestBase request;

        while (true) {
            try {
                retry++;

                CloseableHttpClient httpClient = getHttpClient();
                try {
                    String host = "";
                    if (roundRobin != null) {
                        host = roundRobin.next();
                    } else {
                        host = mgmtUrl.toString();
                    }

                    String url = host + path;
                    switch (method) {
                        case POST:
                            HttpPost postRequest = new HttpPost(url);
                            request = setBody(postRequest, requestBody);
                            break;
                        case PUT:
                            HttpPut putRequest = new HttpPut(url);
                            request = setBody(putRequest, requestBody);
                            break;
                        case DELETE:
                            if (requestBody != null) {
                                HttpDeleteWithBody delRequest = new HttpDeleteWithBody(url);
                                request = setBody(delRequest, requestBody);
                            } else {
                                request = new HttpDelete(url);
                            }
                            break;
                        case GET:
                        default:
                            request = new HttpGet(url);
                            break;
                    }
                    request.setConfig(makeRequestConfig(reqTimeout, host));
                    this.addHeaders(request);
                    try {
                        long startTime = System.currentTimeMillis();
                        response = httpClient.execute(request);
                        long elapsedTime = System.currentTimeMillis() - startTime;
                        if (roundRobin != null) {
                            roundRobin.update(host, (int) elapsedTime, false);
                        }
                    } catch (HttpHostConnectException | ConnectTimeoutException e) {
                        if (roundRobin != null) {
                            roundRobin.update(host, 0, true);
                        }
                        throw e;
                    }
                    int responseCode = response.getStatusLine().getStatusCode();
                    if (responseCode != 200) {
                        HttpEntity entity = response.getEntity();
                        if (entity != null) {
                            StringBuffer result = readHttpEntity(entity);
                            AnkaMgmtCloud.Log("Request failed: %s %s %s: Got %s %s", method, path, requestBody, response.getStatusLine().toString(), result.toString());
                        } else {
                            AnkaMgmtCloud.Log(response.getStatusLine().toString());
                        }
                    }
                    if (responseCode == 401) {
                        throw new AnkaUnAuthenticatedRequestException("Authentication Required");
                    }
                    if (responseCode == 403) {
                        throw new AnkaUnauthorizedRequestException("Not authorized to perform this request");
                    }
                    if (responseCode >= 400) {
                        throw new ClientException(String.format("Request %s %s failed with status code %d", request.getMethod(), request.getURI().toString(), responseCode));
                    }

                    if (responseCode != 200) {
                        AnkaMgmtCloud.Log(String.format("url: %s response: %s", url, response));
                        return null;
                    }
                    HttpEntity entity = response.getEntity();
                    if (entity != null) {
                        StringBuffer result = readHttpEntity(entity);
                        JSONObject jsonResponse = new JSONObject(result.toString());
                        return jsonResponse;
                    }

                } catch (ConnectionPoolTimeoutException e) {
                    throw e; // keep on retrying
                } catch (HttpHostConnectException
                         | ConnectTimeoutException
                         | ClientException
                         | SSLException
                         | NoRouteToHostException
                         | AnkaUnAuthenticatedRequestException
                         | AnkaUnauthorizedRequestException e) {

                    // don't retry on client exception, timeouts or host exceptions
                    throw e;
                } catch (UnsupportedEncodingException e) {
                    e.printStackTrace();
                    throw new RuntimeException(e);
                } catch (Exception e) {
                    e.printStackTrace();
                    throw new AnkaMgmtException(e);
                } finally {
                    if (response != null) {
                        response.close();
                    }
                }
                return null;
            } catch (HttpHostConnectException
                     | ConnectTimeoutException
                     | ClientException
                     | SSLException
                     | NoRouteToHostException
                     | AnkaUnAuthenticatedRequestException
                     | AnkaUnauthorizedRequestException e) {
                // don't retry on client exception
                logException(e);

                throw new AnkaMgmtException(e);
            } catch (Exception e) {
                logException(e);

                if (retry < maxRetries) {
                    continue;
                }

                throw new AnkaMgmtException(e);
            }
        }

    }

    protected StringBuffer readHttpEntity(HttpEntity entity) throws IOException {
        StringBuffer result = new StringBuffer();
        try (BufferedReader rd = new BufferedReader(
                new InputStreamReader(entity.getContent(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = rd.readLine()) != null) {
                result.append(line);
            }
        }
        return result;
    }

    protected CloseableHttpClient getHttpClient() throws CertificateException, UnrecoverableKeyException, NoSuchAlgorithmException, KeyStoreException, KeyManagementException, IOException {
        synchronized (this) {
            if (httpClient == null) {
                httpClient = makeHttpClient();
            }
            return httpClient;
        }
    }

    protected RequestConfig makeRequestConfig(int reqTimeout, String host) {
        RequestConfig.Builder requestBuilder = RequestConfig.custom();
        requestBuilder = requestBuilder.setConnectTimeout(reqTimeout);
        requestBuilder = requestBuilder.setConnectionRequestTimeout(reqTimeout);
        requestBuilder = requestBuilder.setSocketTimeout(reqTimeout);
        requestBuilder = this.handleJenkinsProxy(requestBuilder, host);
        return requestBuilder.build();
    }

    private Builder handleJenkinsProxy(Builder requestBuilder, String host) {
        if (host == null)
            return requestBuilder;

        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null)
            return requestBuilder;

        ProxyConfiguration proxyConfig = jenkins.proxy;
        if (proxyConfig == null)
            return requestBuilder;

        Proxy proxy = proxyConfig.createProxy(host);
        if (proxy == Proxy.NO_PROXY)  // host is in exceptions list
            return requestBuilder;

        String proxyHost = proxyConfig.getName();
        int proxyPort = proxyConfig.getPort();
        requestBuilder = requestBuilder.setProxy(new HttpHost(proxyHost, proxyPort));

        String proxyUserName = proxyConfig.getUserName();
        if (proxyUserName != null && !proxyUserName.isEmpty()) {
            Secret proxySecret = proxyConfig.getSecretPassword();
            credentialsProvider.setCredentials(new AuthScope(proxyHost, proxyPort), new UsernamePasswordCredentials(proxyUserName, Secret.toString(proxySecret)));
        }

        return requestBuilder;
    }

    protected CloseableHttpClient makeHttpClient() throws KeyStoreException, NoSuchAlgorithmException,
            KeyManagementException, CertificateException, IOException, UnrecoverableKeyException {

        RequestConfig defaultRequestConfig = makeRequestConfig(timeout, null);
        HttpClientBuilder builder = HttpClientBuilder.create();
        KeyStore keystore = this.getKeyStore();
        if (controllerUsesHttps() && rootCA != null && !rootCA.isBlank()) {
            if (keystore == null) {
                keystore = KeyStore.getInstance("JKS");
                keystore.load(null);
            }
            Certificate certificate = RootCaCertificateParser.parsePemToCertificate(rootCA);
            keystore.setCertificateEntry("rootCA", certificate);
        }
        if (controllerUsesHttps()) {
            logTlsTrustPosture();
        }

        SSLContext sslContext = this.getSSLContext(keystore);
        PoolingHttpClientConnectionManager cm = getConnectionManager(sslContext);
        builder.setConnectionManager(cm);
        builder.setSSLContext(sslContext);
        builder.disableAutomaticRetries();
        builder.setMaxConnTotal(maxConnections);
        builder.setMaxConnPerRoute(maxConnections);
        builder.setConnectionTimeToLive(connectionKeepAliveSeconds, TimeUnit.SECONDS);
        builder.setDefaultCredentialsProvider(credentialsProvider);

        CloseableHttpClient httpClient = builder.setDefaultRequestConfig(defaultRequestConfig).build();
        return httpClient;

    }

    protected SSLContext getSSLContext(KeyStore keystore) throws KeyStoreException, NoSuchAlgorithmException, KeyManagementException, UnrecoverableKeyException {
        return new SSLContextBuilder()
                .loadTrustMaterial(keystore, getTrustStrategy()).build();
    }

    protected KeyStore getKeyStore() throws CertificateException, NoSuchAlgorithmException, KeyStoreException, IOException {
        return null;
    }

    private PoolingHttpClientConnectionManager getConnectionManager(SSLContext sslContext) {
        RegistryBuilder<ConnectionSocketFactory> reg = RegistryBuilder.
                <ConnectionSocketFactory>create()
                .register("http", PlainConnectionSocketFactory.getSocketFactory())
                .register("https", new SSLConnectionSocketFactory(sslContext, getHostnameVerifier()));
        return new PoolingHttpClientConnectionManager(reg.build());
    }

    private HostnameVerifier getHostnameVerifier() {
        if (skipTLSVerification) {
            return NoopHostnameVerifier.INSTANCE;
        }

        return getDefaultHostnameVerifier();
    }

    protected TrustStrategy getTrustStrategy() {
        if (skipTLSVerification) {
            return TrustAllStrategy.INSTANCE;
        }

        // When a Root CA is configured it is loaded into the truststore (see makeHttpClient) and used
        // as the trust anchor for standard PKIX path validation. We intentionally return null (no custom
        // TrustStrategy) so the keystore-backed trust manager actually verifies the controller certificate
        // against the configured Root CA. Returning TrustSelfSignedStrategy here would trust ANY
        // single-certificate chain and silently bypass the configured Root CA for self-signed controllers.
        return null;
    }

    private void logTlsTrustPosture() {
        if (skipTLSVerification) {
            AnkaMgmtCloud.Log("%s: TLS verification DISABLED (Skip TLS Verification is on). "
                            + "The controller certificate is NOT validated; this is insecure and intended for testing only.",
                    AnkaSdkLog.cloudLabel(cloudName));
        } else if (rootCA != null && !rootCA.isBlank()) {
            AnkaMgmtCloud.Log("%s: TLS verification enabled - validating the controller certificate "
                            + "against the configured Root CA via standard PKIX path validation.",
                    AnkaSdkLog.cloudLabel(cloudName));
        } else {
            AnkaMgmtCloud.Log("%s: TLS verification enabled - validating the controller certificate "
                            + "against the JVM default trust store (no Root CA configured).",
                    AnkaSdkLog.cloudLabel(cloudName));
        }
    }

    protected HttpRequestBase setBody(HttpEntityEnclosingRequestBase request, JSONObject requestBody) throws UnsupportedEncodingException {
        request.setHeader("content-type", "application/json");
        StringEntity body = new StringEntity(requestBody.toString());
        request.setEntity(body);
        return request;
    }

    protected enum RequestMethod {
        GET, POST, DELETE, PUT
    }

    static final class HttpDeleteWithBody extends HttpEntityEnclosingRequestBase {
        public static final String METHOD_NAME = "DELETE";

        public HttpDeleteWithBody(final String uri) {
            super();
            setURI(URI.create(uri));
        }

        public HttpDeleteWithBody(final URI uri) {
            super();
            setURI(uri);
        }

        public HttpDeleteWithBody() {
            super();
        }

        public String getMethod() {
            return METHOD_NAME;
        }
    }
}
