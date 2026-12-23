package com.firesafe.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.firesafe.backend.models.Alert;
import com.firesafe.backend.services.TelegramNotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"notification.retry.initial-delay-ms=50", "alert.list-cache-ttl-seconds=60"})
@AutoConfigureMockMvc
class FireSafeApiIntegrationTest extends RealServices {

    private static final String DOMAIN = "@nhattienchung.vn";
    private static final String PASSWORD = "long-enough-1";

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    PasswordEncoder passwordEncoder;
    @MockitoBean
    TelegramNotificationService telegram;

    final List<Long> delivered = new CopyOnWriteArrayList<>();
    String token;

    @BeforeEach
    void cleanUp() throws Exception {
        answers.clear();
        stored.clear();
        jdbc.update("DELETE FROM alerts");
        jdbc.update("DELETE FROM cameras");
        jdbc.update("DELETE FROM users WHERE username LIKE 'test-%'");
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
        jdbc.update("INSERT INTO users(username, password_hash, email, is_active) VALUES ('test-operator', ?, ?, TRUE)",
                passwordEncoder.encode(PASSWORD), "operator" + DOMAIN);
        delivered.clear();
        doAnswer(call -> delivered.add(call.<Alert>getArgument(0).getId())).when(telegram).sendAlert(any());
        token = login("operator", PASSWORD);
    }

    @Test
    void detectionBecomesOneAlertAndOneNotification() throws Exception {
        long camera = createCamera();
        String reservation = reserve(camera, true);
        reserve(camera, false);

        long alert = body(createAlert(camera, reservation).andExpect(status().isCreated())).get("id").asLong();

        await().untilAsserted(() -> assertThat(delivered).containsExactly(alert));
        createAlert(camera, "someone-else").andExpect(status().isConflict());
        call(get("/api/v1/alerts")).andExpect(jsonPath("$.totalElements").value(1)).andExpect(jsonPath("$.content[0].id").value(alert));
        call(get("/api/v1/alerts").param("cameraId", "" + camera)).andExpect(jsonPath("$.content[0].cameraName").exists());
        call(get("/api/v1/alerts/new-count")).andExpect(status().isOk()).andExpect(jsonPath("$.*").value(1));
        call(get("/api/v1/alerts/" + alert)).andExpect(jsonPath("$.status").value("NEW"));
        call(patch("/api/v1/alerts/" + alert + "/resolve")).andExpect(jsonPath("$.status").value("RESOLVED"));
        call(get("/api/v1/alerts")).andExpect(jsonPath("$.content[0].status").value("RESOLVED"));
        call(delete("/api/v1/alerts/" + alert)).andExpect(status().isNoContent());
        call(get("/api/v1/alerts")).andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void notificationSurvivesTelegramFailures() throws Exception {
        doReturn(false)
                .doThrow(new TelegramNotificationService.TelegramRateLimitException("slow down", null))
                .doReturn(false)
                .doAnswer(call -> delivered.add(call.<Alert>getArgument(0).getId()))
                .when(telegram).sendAlert(any());
        long camera = createCamera();

        long alert = body(createAlert(camera, reserve(camera, true))).get("id").asLong();

        await().untilAsserted(() -> assertThat(delivered).containsExactly(alert));
    }

    @Test
    void camerasCanBeManaged() throws Exception {
        long camera = createCamera();
        call(get("/api/v1/cameras")).andExpect(jsonPath("$.length()").value(1));
        send(put("/api/v1/cameras/" + camera), "{\"name\":\"Kho B\",\"rtspUrl\":\"rtsp://127.0.0.1/b\"}").andExpect(jsonPath("$.name").value("Kho B"));
        call(get("/api/v1/cameras/" + camera)).andExpect(jsonPath("$.name").value("Kho B"));
        send(post("/api/v1/cameras"), "{\"name\":\"\"}").andExpect(status().isBadRequest());
        call(delete("/api/v1/cameras/" + camera)).andExpect(status().isNoContent());
        call(get("/api/v1/cameras/" + camera)).andExpect(status().isNotFound());
        call(patch("/api/v1/alerts/resolve-all")).andExpect(status().isOk());
    }

    @Test
    void newAccountWorksOnlyWhileActive() throws Exception {
        send(post("/api/v1/auth/register"), account("test-new", "new")).andExpect(status().is2xxSuccessful());
        send(post("/api/v1/auth/register"), account("test-new", "new")).andExpect(status().isConflict());
        send(post("/api/v1/auth/login"), account("test-new", "new")).andExpect(status().isUnauthorized());
        long id = jdbc.queryForObject("SELECT id FROM users WHERE username = 'test-new'", Long.class);

        send(put("/api/v1/users/" + id), "{\"active\":true}").andExpect(status().isOk());
        String operator = token;
        token = login("new", PASSWORD);
        call(get("/api/v1/cameras")).andExpect(status().isOk());

        String newcomer = token;
        token = operator;
        send(put("/api/v1/users/" + id), "{\"active\":false}").andExpect(status().isOk());
        token = newcomer;
        assertThat(call(get("/api/v1/cameras")).andReturn().getResponse().getStatus()).as("old token of a deactivated account").isIn(401, 403);
    }

    @Test
    void badRequestsGetTheirOwnStatus() throws Exception {
        assertThat(mvc.perform(get("/api/v1/cameras")).andReturn().getResponse().getStatus()).as("no token").isIn(401, 403);
        send(post("/api/v1/auth/login"), account("test-operator", "nobody")).andExpect(status().isUnauthorized());
        send(post("/api/v1/auth/login"), "not json").andExpect(status().isBadRequest());
        call(get("/api/v1/khong-co")).andExpect(status().isNotFound());
        call(put("/api/v1/alerts")).andExpect(status().isMethodNotAllowed());
        call(get("/api/v1/cameras/abc")).andExpect(status().isBadRequest());
    }

    @Test
    void monitoringAnswersWithoutTheAiWorker() throws Exception {
        createCamera();
        for (String path : List.of("/api/v1/monitoring/summary", "/api/admin/metrics", "/api/v1/metrics/export", "/api/v1/cameras/preview/my", "/actuator/health/liveness")) {
            assertThat(call(get(path)).andReturn().getResponse().getStatus()).as(path).isLessThan(500);
        }
    }

    @Test
    void snapshotIsServedToSignedInUsersAndRemovedWithItsAlert() throws Exception {
        long camera = createCamera();
        stored.put("/snapshots/cam/a.png", new byte[]{1, 2, 3});
        long alert = body(createAlert(camera, reserve(camera, true), "http://minio:9000/snapshots/cam/a.png?signed").andExpect(status().isCreated())).get("id").asLong();

        call(get("/api/v1/alerts/" + alert + "/image")).andExpect(status().isOk()).andExpect(content().bytes(new byte[]{1, 2, 3}));
        assertThat(mvc.perform(get("/api/v1/alerts/" + alert + "/image")).andReturn().getResponse().getStatus()).isIn(401, 403);

        call(delete("/api/v1/alerts/" + alert)).andExpect(status().isNoContent());
        assertThat(stored).doesNotContainKey("/snapshots/cam/a.png");
        call(get("/api/v1/alerts/" + alert + "/image")).andExpect(status().isNotFound());
    }

    @Test
    void detectionIsControlledThroughTheWorker() throws Exception {
        long camera = createCamera();
        String path = "/api/v1/cameras/" + camera + "/detection/";
        call(post(path + "start")).andExpect(status().isBadGateway());
        call(get(path + "status")).andExpect(status().isBadGateway());
        call(get("/api/admin/worker/monitoring/summary")).andExpect(status().isBadGateway());

        answers.put("/api/cameras/start", json(200, "{\"cameraId\":" + camera + ",\"running\":true}"));
        answers.put("/api/cameras/stop", json(200, "{\"cameraId\":" + camera + ",\"running\":false}"));
        answers.put("/api/cameras/" + camera + "/status", json(200, "{\"cameraId\":" + camera + ",\"running\":true,\"inferenceMsAvg\":12.5}"));
        answers.put("/api/monitoring/summary", json(200, "{\"workers\":1}"));
        call(post(path + "start")).andExpect(jsonPath("$.running").value(true));
        call(get(path + "status")).andExpect(jsonPath("$.inferenceMsAvg").value(12.5));
        call(post(path + "stop")).andExpect(jsonPath("$.running").value(false));
        call(get("/api/admin/worker/monitoring/summary")).andExpect(jsonPath("$.workers").value(1));

        answers.put("/api/cameras/start", json(422, "{\"detail\":\"bad stream\"}"));
        call(post(path + "start")).andExpect(status().isBadRequest());
        call(post("/api/v1/cameras/999999/detection/start")).andExpect(status().isNotFound());
        jdbc.update("UPDATE cameras SET is_active = FALSE WHERE id = ?", camera);
        call(post(path + "start")).andExpect(status().isBadRequest());
    }

    @Test
    void previewNeedsAReservationAndRoomOnTheMachine() throws Exception {
        long camera = createCamera();
        String path = "/api/v1/cameras/" + camera;
        answers.put("/api/cameras/" + camera + "/stream.mjpg", json(200, "--frame"));
        call(get(path + "/stream.mjpg")).andExpect(status().isForbidden());

        call(post(path + "/preview/reserve")).andExpect(status().isOk()).andExpect(jsonPath("$.reserved").value(true));
        call(post(path + "/preview/reserve")).andExpect(status().isOk());
        call(post(path + "/preview/keepalive")).andExpect(status().isOk());
        call(get("/api/v1/cameras/preview/my")).andExpect(jsonPath("$.*[0].cameraId").value((int) camera));
        MvcResult stream = call(get(path + "/stream.mjpg")).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(stream)).andExpect(status().isOk()).andExpect(content().string("--frame"));

        call(post(path + "/preview/release")).andExpect(status().isOk());
        call(post(path + "/preview/keepalive")).andExpect(status().isGone());
        call(post(path + "/preview/reserve")).andExpect(status().isOk());
        call(post("/api/v1/cameras/preview/release-all")).andExpect(status().isNoContent());
        call(get(path + "/stream.mjpg")).andExpect(status().isForbidden());

        call(get("/api/v1/detection/capacity")).andExpect(status().isOk());
        prometheusSays(Map.of("up{job=\"node\"}", "1", "node_cpu_seconds_total", "0.05"));
        call(post(path + "/preview/reserve")).andExpect(status().isTooManyRequests());
        call(get("/api/v1/detection/capacity")).andExpect(status().isTooManyRequests());
        prometheusSays(Map.of("up{job=\"node\"}", "1", "node_cpu_seconds_total", "0.5", "up{job=\"gpu\"}", "1", "dcgm_gpu_utilization", "95"));
        call(get("/api/v1/detection/capacity")).andExpect(status().isTooManyRequests());
        call(post(path + "/preview/reserve")).andExpect(status().isOk());
    }

    @Test
    void adminPageShowsWhatPrometheusReports() throws Exception {
        prometheusSays(Map.of("up{job=\"backend\"}", "1", "up{job=\"node\"}", "1", "node_cpu_seconds_total", "0.25", "firesafe_ai_camera_running", "1"));

        String page = call(get("/api/admin/metrics")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(page).contains("75").doesNotContain("Prometheus unavailable");
        assertThat(call(get("/api/admin/metrics")).andReturn().getResponse().getContentAsString()).as("second answer comes from the cache").isEqualTo(page);
    }

    /** Each query gets the value of the first key it contains, or no result. */
    private void prometheusSays(Map<String, String> values) {
        answers.put("/api/v1/query", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String result = values.entrySet().stream().filter(e -> query.contains(e.getKey())).findFirst()
                    .map(e -> "{\"metric\":{\"camera_id\":\"1\"},\"value\":[0,\"" + e.getValue() + "\"]}").orElse("");
            json(200, "{\"data\":{\"result\":[" + result + "]}}").handle(exchange);
        });
    }

    private long createCamera() throws Exception {
        return body(send(post("/api/v1/cameras"), "{\"name\":\"Kho A\",\"rtspUrl\":\"rtsp://127.0.0.1/a\",\"location\":\"Tầng 1\"}").andExpect(status().isCreated())).get("id").asLong();
    }

    private String reserve(long camera, boolean expected) throws Exception {
        JsonNode reservation = body(send(post("/api/v1/alerts/reservations"), "{\"cameraId\":" + camera + ",\"label\":\"fire\"}").andExpect(status().isOk()));
        assertThat(reservation.get("reserved").asBoolean()).isEqualTo(expected);
        return reservation.get("reservationToken").asText();
    }

    private ResultActions createAlert(long camera, String reservation) throws Exception {
        return createAlert(camera, reservation, "");
    }

    private ResultActions createAlert(long camera, String reservation, String imageUrl) throws Exception {
        return send(post("/api/v1/alerts"), """
                {"cameraId":%d,"label":"fire","confidence":0.91,"reservationToken":"%s","imageUrl":"%s","detectedAt":"2026-12-22T10:00:00"}
                """.formatted(camera, reservation, imageUrl));
    }

    private String account(String username, String email) {
        return "{\"username\":\"%s\",\"email\":\"%s\",\"password\":\"%s\"}".formatted(username, email + DOMAIN, PASSWORD);
    }

    private String login(String email, String password) throws Exception {
        return body(mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + DOMAIN + "\",\"password\":\"" + password + "\"}")).andExpect(status().isOk())).get("token").asText();
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String content) throws Exception {
        return call(request.contentType(MediaType.APPLICATION_JSON).content(content));
    }

    private ResultActions call(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + token));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString());
    }
}
