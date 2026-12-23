package com.firesafe.backend.services;

import com.firesafe.backend.models.Alert;
import com.firesafe.backend.models.Camera;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.client.MockServerRestTemplateCustomizer;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TelegramNotificationServiceTest {

    private static final String API = "https://api.telegram.org/bottoken/";
    private static final String SNAPSHOT = "http://minio:9000/snapshots/cam-1/a.png?signed";

    private final MinioService minio = mock(MinioService.class);
    private MockRestServiceServer telegram;
    private TelegramNotificationService service;

    @BeforeEach
    void setUp() {
        MockServerRestTemplateCustomizer customizer = new MockServerRestTemplateCustomizer();
        service = new TelegramNotificationService(minio, new RestTemplateBuilder(customizer));
        telegram = customizer.getServer();
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "botToken", "token");
        ReflectionTestUtils.setField(service, "chatId", "42");
    }

    @Test
    void messageNamesThePlaceAndEscapesWhatPeopleTyped() {
        telegram.expect(requestTo(API + "sendMessage"))
                .andExpect(jsonPath("$.chat_id").value("42"))
                .andExpect(jsonPath("$.text").value(allOf(
                        containsString("Kho A &lt; B &amp; C"), containsString("Tầng 1"), containsString("FIRE"),
                        containsString("91%"), containsString("10:00:00 22/12/2026"), containsString("#7"))))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThat(service.sendAlert(alert("Kho A < B & C", "Tầng 1", null))).isTrue();
        telegram.verify();
    }

    @Test
    void snapshotIsSentAsAPhoto() {
        when(minio.readObjectBytesByUrl(SNAPSHOT)).thenReturn(Optional.of(new byte[]{1, 2, 3}));
        telegram.expect(requestTo(API + "sendPhoto"))
                .andExpect(content().string(allOf(containsString("filename=\"a.png\""), containsString("caption"))))
                .andRespond(withSuccess());

        assertThat(service.sendAlert(alert("Kho", null, SNAPSHOT))).isTrue();
        telegram.verify();
    }

    @Test
    void alertStillGoesOutWithoutItsPicture() {
        when(minio.readObjectBytesByUrl(SNAPSHOT)).thenReturn(Optional.empty());
        telegram.expect(requestTo(SNAPSHOT)).andRespond(withStatus(HttpStatus.NOT_FOUND));
        telegram.expect(requestTo(API + "sendMessage")).andExpect(jsonPath("$.text").value(containsString("Không xác định"))).andRespond(withSuccess());

        assertThat(service.sendAlert(alert("Kho", " ", SNAPSHOT))).isTrue();
        telegram.verify();
    }

    @Test
    void alertStillGoesOutWhenThePictureIsRefused() {
        when(minio.readObjectBytesByUrl(SNAPSHOT)).thenReturn(Optional.of("not a picture".getBytes(StandardCharsets.UTF_8)));
        telegram.expect(requestTo(API + "sendPhoto")).andRespond(withStatus(HttpStatus.BAD_REQUEST).body("IMAGE_PROCESS_FAILED"));
        telegram.expect(requestTo(API + "sendMessage")).andRespond(withSuccess());

        assertThat(service.sendAlert(alert("Kho", "", SNAPSHOT))).isTrue();
        telegram.verify();
    }

    @Test
    void failuresAreToldApart() {
        telegram.expect(requestTo(API + "sendMessage")).andRespond(withServerError());
        telegram.expect(requestTo(API + "sendMessage")).andRespond(withException(new SocketTimeoutException("silent")));
        telegram.expect(requestTo(API + "sendMessage")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        telegram.expect(requestTo(API + "sendMessage")).andRespond(withStatus(HttpStatus.FORBIDDEN));
        Alert alert = alert("Kho", "Tầng 1", null);

        assertThat(service.sendAlert(alert)).isFalse();
        assertThat(service.sendAlert(alert)).isFalse();
        assertThatThrownBy(() -> service.sendAlert(alert)).isInstanceOf(TelegramNotificationService.TelegramRateLimitException.class);
        assertThatThrownBy(() -> service.sendAlert(alert)).isInstanceOf(TelegramNotificationService.TelegramQuotaException.class);
    }

    @Test
    void nothingIsSentWhileSwitchedOff() {
        ReflectionTestUtils.setField(service, "enabled", false);

        assertThat(service.sendAlert(alert("Kho", null, SNAPSHOT))).isTrue();
        telegram.verify();
    }

    private Alert alert(String camera, String location, String imageUrl) {
        Camera at = new Camera();
        at.setName(camera);
        at.setLocation(location);
        Alert alert = new Alert();
        alert.setId(7L);
        alert.setCamera(at);
        alert.setLabel("fire");
        alert.setConfidence(new BigDecimal("0.91"));
        alert.setImageUrl(imageUrl);
        alert.setDetectedAt(LocalDateTime.of(2026, 12, 22, 10, 0));
        return alert;
    }
}
