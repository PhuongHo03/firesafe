package com.firesafe.backend.services;

import com.firesafe.backend.models.Alert;
import com.firesafe.backend.repositories.AlertRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationWorker {

    private final AlertRepository alertRepository;
    private final TelegramNotificationService telegramService;

    @Value("${notification.retry.max-attempts:8}")
    private int maxAttempts;

    @Value("${notification.retry.initial-delay-ms:1000}")
    private long initialDelayMs;

    @Value("${notification.retry.multiplier:2.0}")
    private double multiplier;

    @RabbitListener(queues = "#{@notificationQueueNames}")
    public void processNotification(Long alertId) {
        log.info("Received notification job for alert ID: {}", alertId);

        Alert alert = alertRepository.findWithCameraById(alertId).orElse(null);
        if (alert == null) {
            log.warn("Alert ID {} not found in DB, skipping notification", alertId);
            return;
        }

        sendWithRetry(alert);
    }

    /**
     * Waits longer after every failure, whatever the reason: a refused connection or a Telegram server error comes
     * back as {@code false}, and trying again at once would use up every attempt within the same short outage.
     */
    private void sendWithRetry(Alert alert) {
        long delay = initialDelayMs;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String reason = "send failed";
            try {
                if (telegramService.sendAlert(alert)) {
                    log.info("Notification sent successfully for alert ID: {} (attempt {})", alert.getId(), attempt);
                    return;
                }
            } catch (TelegramNotificationService.TelegramQuotaException e) {
                // Quota exceeded / bot bị block → KHÔNG retry, alert admin
                log.error("Telegram quota exceeded or bot blocked. Alert ID: {}. " +
                        "Action required: check bot token or Telegram account limits.", alert.getId());
                notifyAdmin(alert);
                return;
            } catch (Exception e) {
                reason = e.getMessage();
            }

            if (attempt < maxAttempts) {
                log.warn("Notification attempt {}/{} for alert ID {} failed ({}). Retrying in {}ms...",
                        attempt, maxAttempts, alert.getId(), reason, delay);
                sleep(delay);
                delay = (long) (delay * multiplier);
            }
        }
        notifyAdmin(alert);
    }

    /**
     * Khi notification channel không khả dụng, ghi log ở mức ERROR
     * để monitoring (Prometheus alert rule) hoặc admin có thể phát hiện.
     * TODO: có thể gửi email admin hoặc ghi vào bảng riêng trong DB.
     */
    private void notifyAdmin(Alert alert) {
        log.error("[ADMIN ALERT] Cannot send notification for alert ID={}. " +
                "Camera={}, Label={}, Time={}. " +
                "Notification channel unavailable.",
                alert.getId(),
                alert.getCamera().getName(),
                alert.getLabel(),
                alert.getDetectedAt());
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
