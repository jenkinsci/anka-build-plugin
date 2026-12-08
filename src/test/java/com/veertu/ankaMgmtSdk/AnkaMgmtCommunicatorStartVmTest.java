package com.veertu.ankaMgmtSdk;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class AnkaMgmtCommunicatorStartVmTest {

    @Test
    public void startVm_sendsDiskSizeInGigabytes() throws Exception {
        AtomicReference<JSONObject> capturedBody = new AtomicReference<>();

        capturingCommunicator(capturedBody).startVm(
                "tpl", null, "name-template", null, null, 0, "node", "ext", 0, 0, 100);

        JSONObject disk = capturedBody.get().getJSONObject("disk");
        assertThat(disk.getString("size"), is("100G"));
        assertThat(disk.getBoolean("skip_container_resize"), is(false));
    }

    @Test
    public void startVm_omitsDiskWhenZero() throws Exception {
        AtomicReference<JSONObject> capturedBody = new AtomicReference<>();

        capturingCommunicator(capturedBody).startVm(
                "tpl", null, "name-template", null, null, 0, "node", "ext", 0, 0, 0);

        assertFalse(capturedBody.get().has("disk"));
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
