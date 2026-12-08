package com.yoga.fall;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
public class FallApplication {

    public static void main(String[] args) {
        SpringApplication.run(FallApplication.class, args);
    }
}

/**
 * Stores the current fall detection and device status.
 * Data is held in memory and resets when the server restarts.
 */
@Component
class FallStore {

    private int totalFalls = 0;
    private int emailsSent = 0;
    private boolean alarmActive = false;
    private double currentG = 1.0;
    private long lastSeen = 0;
    private String emailStatus = "READY";

    private final LinkedList<Map<String, Object>> events =
            new LinkedList<>();

    synchronized void heartbeat(double g) {
        currentG = g;
        lastSeen = System.currentTimeMillis();
    }

    synchronized boolean fall(double g) {
        lastSeen = System.currentTimeMillis();

        boolean isNew = !alarmActive;
        alarmActive = true;

        if (isNew) {
            totalFalls++;
            addEvent("fall", g);
        }

        return isNew;
    }

    synchronized void cancel(String reason) {
        lastSeen = System.currentTimeMillis();
        alarmActive = false;
        addEvent("cancel", currentG);
    }

    synchronized void emailSent() {
        emailsSent++;
        emailStatus = "SENT";
    }

    synchronized void emailStatus(String status) {
        emailStatus = status;
    }

    private void addEvent(String type, double g) {
        Map<String, Object> event = new LinkedHashMap<>();

        event.put("type", type);
        event.put("g", g);
        event.put("time", System.currentTimeMillis());

        events.addFirst(event);

        while (events.size() > 50) {
            events.removeLast();
        }
    }

    synchronized Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();

        result.put("totalFalls", totalFalls);
        result.put("emailsSent", emailsSent);
        result.put("emailStatus", emailStatus);
        result.put("alarmActive", alarmActive);
        result.put("currentG", currentG);

        result.put(
                "deviceOnline",
                System.currentTimeMillis() - lastSeen < 5000
        );

        result.put("events", new ArrayList<>(events));

        return result;
    }
}

/**
 * Sends email notifications using the Resend HTTPS API.
 * This avoids the SMTP port restrictions on Render Free.
 */
@Component
class AlertMailer {

    private static final Logger log =
            LoggerFactory.getLogger(AlertMailer.class);

    private static final long COOLDOWN_MS = 30_000;

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss");

    private final FallStore store;
    private final String to;
    private final String apiKey;
    private final String from;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final ObjectMapper mapper = new ObjectMapper();

    private final AtomicBoolean busy = new AtomicBoolean(false);

    private volatile long lastAlert = 0;
    private volatile long lastTest = 0;

    AlertMailer(
            FallStore store,
            @Value("${alert.to:}") String to,
            @Value("${resend.api-key:}") String apiKey,
            @Value("${resend.from:}") String from) {

        this.store = store;
        this.to = to;
        this.apiKey = apiKey;
        this.from = from;

        if (to.isBlank() || apiKey.isBlank() || from.isBlank()) {
            log.warn(
                    "Resend is not configured. Check RESEND_API_KEY, RESEND_FROM and ALERT_TO."
            );
        } else {
            log.info("Resend email service is configured.");
        }
    }

    void sendFallAlert(double g) {

        if (System.currentTimeMillis() - lastAlert < COOLDOWN_MS) {
            log.info("Fall alert email skipped because of cooldown.");
            return;
        }

        String time = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"))
                .format(TIME);

        String body =
                "EMERGENCY ALERT!\n\n"
                + "A fall has been detected by the MPU6050 sensor.\n\n"
                + "FALL DETAILS\n"
                + "----------------------------\n"
                + "Status: FALL DETECTED\n"
                + "Acceleration: " + String.format("%.2f", g) + " g\n"
                + "Detection Time: " + time + "\n"
                + "Device: ESP32 + MPU6050\n"
                + "System: FallGuard Dashboard\n"
                + "----------------------------\n\n"
                + "Please check the person's condition immediately.\n\n"
                + "This is an automatic emergency alert.";

        send(
                "EMERGENCY ALERT - FALL DETECTED!",
                body,
                true
        );
    }

    boolean sendTest() {

        long now = System.currentTimeMillis();

        if (now - lastTest < COOLDOWN_MS) {
            log.info("Test email skipped because of cooldown.");
            return false;
        }

        boolean started = send(
                "Fall Detector Test Email",
                "This is a test email from your MPU6050 Fall Detection System.\n\n"
                        + "Resend email notification is working.",
                false
        );

        if (started) {
            lastTest = now;
        }

        return started;
    }

    private boolean send(
            String subject,
            String body,
            boolean emergency) {

        if (to.isBlank() || apiKey.isBlank() || from.isBlank()) {
            log.error("Email not sent: Resend configuration is incomplete.");
            store.emailStatus("NOT CONFIGURED");
            return false;
        }

        if (!busy.compareAndSet(false, true)) {
            log.info("Email skipped: another email is already sending.");
            return false;
        }

        store.emailStatus("SENDING");

        CompletableFuture.runAsync(() -> {

            try {
                Map<String, Object> payload = new LinkedHashMap<>();

                payload.put("from", from);
                payload.put("to", List.of(to));
                payload.put("subject", subject);
                payload.put("text", body);

                String json = mapper.writeValueAsString(payload);

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.resend.com/emails"))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build();

                HttpResponse<String> response = client.send(
                        request,
                        HttpResponse.BodyHandlers.ofString()
                );

                if (response.statusCode() >= 200
                        && response.statusCode() < 300) {

                    store.emailSent();

                    if (emergency) {
                        lastAlert = System.currentTimeMillis();
                    }

                    log.info("Resend email sent successfully.");

                } else {

                    log.error(
                            "Resend API error. HTTP status: {}. Response: {}",
                            response.statusCode(),
                            response.body()
                    );

                    store.emailStatus("FAILED");
                }

            } catch (Exception ex) {

                log.error("Resend email request failed.", ex);
                store.emailStatus("FAILED");

            } finally {
                busy.set(false);
            }

        });

        return true;
    }
}

/**
 * API routes used by the ESP32 and the dashboard.
 */
@RestController
@CrossOrigin(origins = "${cors.origin:*}")
class FallController {

    private final FallStore store;
    private final AlertMailer mailer;
    private final String apiKey;

    FallController(
            FallStore store,
            AlertMailer mailer,
            @Value("${api.key:}") String apiKey) {

        this.store = store;
        this.mailer = mailer;
        this.apiKey = apiKey;
    }

    private void check(String key) {

        if (!apiKey.isBlank() && !apiKey.equals(key)) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Invalid API key"
            );
        }
    }

    // ESP32: report a detected fall
    @GetMapping("/fall")
    String fall(
            @RequestParam double g,
            @RequestParam(required = false) String key) {

        check(key);

        store.fall(g);
        mailer.sendFallAlert(g);

        return "OK";
    }

    // ESP32: cancel the active alarm
    @GetMapping("/cancel")
    String cancel(
            @RequestParam(required = false) String key) {

        check(key);

        store.cancel("device");

        return "OK";
    }

    // ESP32: send device heartbeat and acceleration reading
    @GetMapping("/status")
    String status(
            @RequestParam double g,
            @RequestParam(required = false) Integer alarm,
            @RequestParam(required = false) String key) {

        check(key);

        store.heartbeat(g);

        return "OK";
    }

    // Dashboard: get current system state
    @GetMapping("/api/state")
    Map<String, Object> state() {
        return store.snapshot();
    }

    // Dashboard: acknowledge and clear the alarm
    @PostMapping("/api/acknowledge")
    String acknowledge() {

        store.cancel("dashboard");

        return "OK";
    }

    // Dashboard: send a test email
    @PostMapping("/api/test-email")
    String testEmail() {

        return mailer.sendTest() ? "SENDING" : "SKIPPED";
    }
}
