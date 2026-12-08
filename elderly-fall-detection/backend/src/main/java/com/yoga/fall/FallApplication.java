package com.yoga.fall;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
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

/** In-memory state. Resets when the server restarts. Mirrors the Swing Dashboard's behaviour. */
@Component
class FallStore {
    private int totalFalls = 0;
    private int emailsSent = 0;
    private boolean alarmActive = false;
    private double currentG = 1.0;
    private long lastSeen = 0;
    private String emailStatus = "READY";
    private final LinkedList<Map<String, Object>> events = new LinkedList<>();

    /** /status only updates the reading; it never clears or raises the alarm. */
    synchronized void heartbeat(double g) {
        currentG = g;
        lastSeen = System.currentTimeMillis();
    }

    /** Counts a fall only when no alarm is already active (same as the Swing app). */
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

    synchronized void deviceSeen() {
        lastSeen = System.currentTimeMillis();
    }

    synchronized void emailSent() {
        emailsSent++;
        emailStatus = "SENT";
    }

    synchronized void emailStatus(String s) {
        emailStatus = s;
    }

    private void addEvent(String type, double g) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("type", type);
        e.put("g", g);
        e.put("time", System.currentTimeMillis());
        events.addFirst(e);
        while (events.size() > 50) events.removeLast();
    }

    synchronized Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalFalls", totalFalls);
        m.put("emailsSent", emailsSent);
        m.put("emailStatus", emailStatus);
        m.put("alarmActive", alarmActive);
        m.put("currentG", currentG);
        m.put("deviceOnline", System.currentTimeMillis() - lastSeen < 5000);
        m.put("events", new ArrayList<>(events));
        return m;
    }
}

/**
 * Gmail SMTP, using the same environment variables as the Swing dashboard:
 * DASHBOARD_GMAIL and DASHBOARD_APP_PASSWORD. Recipient comes from ALERT_TO.
 * Rules copied from the Swing app: one email at a time, 30 s cooldown after a
 * successful alert, and every successful email (including tests) is counted.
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
            log.warn("Resend email disabled: check RESEND_API_KEY, RESEND_FROM and ALERT_TO");
        } else {
            log.info("Resend email service configured");
        }
    }

    void sendFallAlert(double g) {
        if (System.currentTimeMillis() - lastAlert < COOLDOWN_MS) {
            log.info("Alert email skipped: cooldown");
            return;
        }

        String time = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"))
                .format(TIME);

        String body = "EMERGENCY ALERT!\n\n"
                + "A fall has been detected by the MPU6050 sensor.\n\n"
                + "FALL DETAILS\n----------------------------\n"
                + "Status: FALL DETECTED\n"
                + "Acceleration: " + String.format("%.2f", g) + " g\n"
                + "Detection Time: " + time + "\n"
                + "Device: ESP32 + MPU6050\n"
                + "System: FallGuard Dashboard\n"
                + "----------------------------\n\n"
                + "Please check the person's condition immediately.\n\n"
                + "This is an automatic emergency alert.";

        send("EMERGENCY ALERT - FALL DETECTED!", body, true);
    }

    boolean sendTest() {
        if (System.currentTimeMillis() - lastTest < COOLDOWN_MS) {
            return false;
        }

        lastTest = System.currentTimeMillis();

        return send(
                "Fall Detector Test Email",
                "This is a test email from your MPU6050 Fall Detection System.\n\n"
                        + "Resend email notification is working.",
                false
        );
    }

    private boolean send(String subject, String body, boolean emergency) {
        if (to.isBlank() || apiKey.isBlank() || from.isBlank()) {
            store.emailStatus("NOT CONFIGURED");
            return false;
        }

        if (!busy.compareAndSet(false, true)) {
            log.info("Email skipped: another email is sending");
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

                    log.info("Resend email sent successfully");

                } else {
                    log.error("Resend API failed: HTTP {} - {}",
                            response.statusCode(), response.body());

                    store.emailStatus("FAILED");
                }

            } catch (Exception ex) {
                log.error("Resend email failed", ex);
                store.emailStatus("FAILED");

            } finally {
                busy.set(false);
            }
        });

        return true;
    }
}

    void sendFallAlert(double g) {
        if (System.currentTimeMillis() - lastAlert < COOLDOWN_MS) {
            log.info("Alert email skipped: cooldown");
            return;
        }
        String time = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).format(TIME);
        String body = "EMERGENCY ALERT!\n\n"
                + "A fall has been detected by the MPU6050 sensor.\n\n"
                + "FALL DETAILS\n----------------------------\n"
                + "Status: FALL DETECTED\n"
                + "Acceleration: " + String.format("%.2f", g) + " g\n"
                + "Detection Time: " + time + "\n"
                + "Device: ESP32 + MPU6050\n"
                + "System: FallGuard Dashboard\n"
                + "----------------------------\n\n"
                + "Please check the person's condition immediately.\n\n"
                + "This is an automatic emergency alert.";
        send("EMERGENCY ALERT - FALL DETECTED!", body, true);
    }

    /** Returns false if skipped (cooldown, busy or not configured). */
    boolean sendTest() {
        if (System.currentTimeMillis() - lastTest < COOLDOWN_MS) return false;
        lastTest = System.currentTimeMillis();
        return send("Fall Detector Test Email",
                "This is a test email from your MPU6050 Fall Detection System.\n\n"
                        + "Gmail email notification is working.", false);
    }

    private boolean send(String subject, String body, boolean emergency) {
        if (sender == null) {
            store.emailStatus("NOT CONFIGURED");
            return false;
        }
        if (!busy.compareAndSet(false, true)) {
            log.info("Email skipped: another email is sending");
            return false;
        }
        store.emailStatus("SENDING");
        CompletableFuture.runAsync(() -> {
            try {
                SimpleMailMessage msg = new SimpleMailMessage();
                msg.setFrom(user);
                msg.setTo(to);
                msg.setSubject(subject);
                msg.setText(body);
                sender.send(msg);
                store.emailSent();
                if (emergency) lastAlert = System.currentTimeMillis();   // cooldown starts after success
            } catch (Exception ex) {
                log.error("Email failed: {}", ex.getMessage());
                store.emailStatus("FAILED");
            } finally {
                busy.set(false);
            }
        });
        return true;
    }
}

/** Same GET routes the ESP32 already calls, plus the dashboard API. */
@RestController
@CrossOrigin(origins = "${cors.origin:*}")
class FallController {
    private final FallStore store;
    private final AlertMailer mailer;
    private final String apiKey;

    FallController(FallStore store, AlertMailer mailer, @Value("${api.key:}") String apiKey) {
        this.store = store;
        this.mailer = mailer;
        this.apiKey = apiKey;
    }

    private void check(String key) {
        if (!apiKey.isBlank() && !apiKey.equals(key)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "bad key");
        }
    }

    // ---- called by the ESP32 ----

    @GetMapping("/fall")
    String fall(@RequestParam double g, @RequestParam(required = false) String key) {
        check(key);
        store.fall(g);
        mailer.sendFallAlert(g);   // has its own 30 s cooldown and one-at-a-time guard
        return "OK";
    }

    @GetMapping("/cancel")
    String cancel(@RequestParam(required = false) String key) {
        check(key);
        store.cancel("device");
        return "OK";
    }

    @GetMapping("/status")
    String status(@RequestParam double g, @RequestParam(required = false) Integer alarm,
                  @RequestParam(required = false) String key) {
        check(key);
        store.heartbeat(g);
        return "OK";
    }

    // ---- called by the dashboard page ----

    @GetMapping("/api/state")
    Map<String, Object> state() {
        return store.snapshot();
    }

    @PostMapping("/api/acknowledge")
    String acknowledge() {
        store.cancel("dashboard");
        return "OK";
    }

    @PostMapping("/api/test-email")
    String testEmail() {
        return mailer.sendTest() ? "SENDING" : "SKIPPED";
    }
}
