package com.veertu.ankaMgmtSdk;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class AnkaMgmtCommunicatorStartVmTest {

    @Test
    public void startVm_sendsDiskSizeInGigabytes() throws Exception {
        AtomicReference<JSONObject> capturedBody = new AtomicReference<>();

        capturingCommunicator(capturedBody).startVm(
                "tpl", null, "name-template", null, null, 0, "node", "ext", 0, 0, 100);

        assertDisk(capturedBody.get(), "100G");
    }

    @Test
    public void startVm_omitsDiskWhenZero() throws Exception {
        AtomicReference<JSONObject> capturedBody = new AtomicReference<>();

        capturingCommunicator(capturedBody).startVm(
                "tpl", null, "name-template", null, null, 0, "node", "ext", 0, 0, 0);

        assertFalse(capturedBody.get().has("disk"));
    }

    @Test
    public void startVm_legacyOverloadDefaultsDiskToZero() throws Exception {
        AtomicReference<JSONObject> capturedBody = new AtomicReference<>();

        capturingCommunicator(capturedBody).startVm(
                "tpl", null, "name-template", null, null, 0, "node", "ext", 4, 8192);

        assertFalse(capturedBody.get().has("disk"));
        assertThat(capturedBody.get().getInt("vcpu"), is(4));
        assertThat(capturedBody.get().getInt("vram"), is(8192));
    }

    @Test
    public void startVm_preservesDiskOnNoSuchTagRetry() throws Exception {
        List<JSONObject> capturedBodies = new ArrayList<>();
        AnkaMgmtCommunicator communicator = new AnkaMgmtCommunicator("http://127.0.0.1:9") {
            @Override
            protected JSONObject doRequest(RequestMethod method, String path, JSONObject requestBody, int reqTimeout) {
                capturedBodies.add(requestBody);
                JSONObject response = new JSONObject();
                if (capturedBodies.size() == 1) {
                    response.put("status", "FAIL");
                    response.put("message", "No such tag missing-tag");
                    return response;
                }
                response.put("status", "OK");
                response.put("body", new JSONArray().put("vm-instance-1"));
                return response;
            }
        };

        String instanceId = communicator.startVm(
                "tpl", "missing-tag", "name-template", null, null, 0, "node", "ext", 0, 0, 100);

        assertThat(instanceId, is("vm-instance-1"));
        assertThat(capturedBodies, hasSize(2));
        assertThat(capturedBodies.get(0).getString("tag"), is("missing-tag"));
        assertDisk(capturedBodies.get(0), "100G");
        assertFalse(capturedBodies.get(1).has("tag"));
        assertDisk(capturedBodies.get(1), "100G");
    }

    private static void assertDisk(JSONObject requestBody, String expectedSize) {
        JSONObject disk = requestBody.getJSONObject("disk");
        assertThat(disk.getString("size"), is(expectedSize));
        assertThat(disk.getBoolean("skip_container_resize"), is(false));
    }

    private static AnkaMgmtCommunicator capturingCommunicator(AtomicReference<JSONObject> capturedBody) {
        return new AnkaMgmtCommunicator("http://127.0.0.1:9") {
            @Override
            protected JSONObject doRequest(RequestMethod method, String path, JSONObject requestBody, int reqTimeout) {
                capturedBody.set(requestBody);
                JSONObject response = new JSONObject();
                response.put("status", "OK");
                response.put("body", new JSONArray().put("vm-instance-1"));
                return response;
            }
        };
    }
}
