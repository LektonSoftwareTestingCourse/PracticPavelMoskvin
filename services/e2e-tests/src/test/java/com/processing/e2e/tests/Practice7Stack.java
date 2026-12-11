package com.processing.e2e.tests;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.apache.http.params.CoreConnectionPNames;
import org.awaitility.core.ConditionFactory;
import org.testng.Reporter;

import java.io.IOException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

final class Practice7Stack {
    private static final String GATEWAY = setting("E2E_GATEWAY_URL", "http://localhost:8080");
    private static final String BIN_LOOKUP = setting("E2E_BIN_URL", "http://localhost:8096");
    private static final String DB_URL = setting("E2E_DB_URL", "jdbc:postgresql://localhost:5432/smp_db");
    private static final String DB_USER = setting("E2E_DB_USER", "smp_user");
    private static final String DB_PASSWORD = setting("E2E_DB_PASSWORD", "smp_password");
    private static final int STAN_RANGE = 1_000_000;
    private static final AtomicInteger NEXT_STAN = new AtomicInteger(ThreadLocalRandom.current().nextInt(STAN_RANGE));
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final RestAssuredConfig HTTP = RestAssuredConfig.config().httpClient(
            HttpClientConfig.httpClientConfig()
                    .setParam(CoreConnectionPNames.CONNECTION_TIMEOUT, 2_000)
                    .setParam(CoreConnectionPNames.SO_TIMEOUT, 15_000));

    record Purchase(String pan, int amount, String stan, String terminalId, Instant time) {
    }

    record Reply(int status, JsonNode body) {
    }

    String createCard(int balance, int dailyLimit, int monthlyLimit) throws IOException {
        Response response = post("/api/cards", Map.of(
                "bin", "400000", "cardholderName", "PRACTICE E TWO E", "currencyCode", "643",
                "initialBalance", balance, "dailyLimit", dailyLimit, "monthlyLimit", monthlyLimit));
        Reply card = report("POST /api/cards", response);
        assertEquals(card.status(), 201, "Создание карты");
        String pan = card.body().path("pan").asText();
        assertTrue(pan.matches("[0-9]{16}"), "PAN созданной карты");
        return pan;
    }

    Purchase purchase(String pan, int amount, Instant time) {
        String stan = String.format(Locale.ROOT, "%06d", NEXT_STAN.getAndUpdate(value -> (value + 1) % STAN_RANGE));
        String terminalId = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        return new Purchase(pan, amount, stan, terminalId, time);
    }

    Reply authorize(Purchase purchase) throws IOException {
        Map<String, Object> body = Map.ofEntries(
                Map.entry("pan", purchase.pan()), Map.entry("amount", purchase.amount()),
                Map.entry("stan", purchase.stan()), Map.entry("terminalId", purchase.terminalId()),
                Map.entry("transmissionDateTime", purchase.time().toString()),
                Map.entry("mti", "0100"), Map.entry("processingCode", "000000"), Map.entry("currencyCode", "643"),
                Map.entry("terminalType", "POS"), Map.entry("merchantId", "MERCH0000000001"),
                Map.entry("mcc", "5411"), Map.entry("acquirerId", "ACQ001"));
        Reporter.log("POST /api/transactions request " + JSON.writeValueAsString(body), true);
        return report("POST /api/transactions", post("/api/transactions", body));
    }

    Reply rollback(Purchase purchase, String rrn) throws IOException {
        String path = "/api/cards/" + purchase.pan() + "/rollback";
        return report("POST " + path, post(path, Map.of(
                "pan", purchase.pan(), "rrn", rrn, "amount", purchase.amount())));
    }

    JsonNode state(String step, String pan) throws SQLException, IOException {
        JsonNode state = query("""
                WITH card AS (SELECT ?::varchar AS pan)
                SELECT jsonb_build_object(
                    'balance', (SELECT available_balance FROM cards WHERE pan = card.pan),
                    'limits', (SELECT coalesce(jsonb_agg(to_jsonb(l) - 'pan' - 'id' ORDER BY usage_date), '[]')
                               FROM limit_usage l WHERE pan = card.pan),
                    'reservations', (SELECT coalesce(jsonb_agg(jsonb_build_object(
                                              'rrn', rrn, 'status', status, 'amount', reservation_amount)
                                              ORDER BY rrn), '[]') FROM reservations WHERE pan = card.pan),
                    'rollbacks', (SELECT coalesce(jsonb_agg(jsonb_build_object('rrn', rrn, 'amount', rollback_amount)
                                            ORDER BY rrn), '[]') FROM reservation_rollbacks WHERE pan = card.pan))
                FROM card
                """, pan);
        Reporter.log("PostgreSQL " + step + " PAN=" + pan + " " + state, true);
        return state;
    }

    JsonNode transactions(Purchase purchase) throws SQLException, IOException {
        return query("""
                SELECT coalesce(jsonb_agg(jsonb_build_object(
                    'stan', stan, 'terminalId', terminal_id, 'rrn', rrn, 'status', status, 'amount', amount,
                    'authCode', auth_code, 'declineReason', decline_reason, 'issuerId', issuer_id)
                    ORDER BY created_at), '[]') FROM transactions WHERE pan = ? AND stan = ? AND terminal_id = ?
                """, purchase.pan(), purchase.stan(), purchase.terminalId());
    }

    Reply search(Purchase purchase) throws IOException {
        Response response = request(GATEWAY).queryParam("pan", purchase.pan())
                .get("/api/transactions/search");
        return new Reply(response.statusCode(), JSON.readTree(response.asString()));
    }

    JsonNode notifications(String pan) throws SQLException, IOException {
        return query("""
                SELECT coalesce(jsonb_agg(jsonb_build_object('type', event_type, 'payload', payload)
                    ORDER BY received_at), '[]') FROM card_notifications WHERE payload->>'pan' = ?
                """, pan);
    }

    private JsonNode query(String statement, String... parameters) throws SQLException, IOException {
        try (var connection = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
             var query = connection.prepareStatement(statement)) {
            query.setQueryTimeout(5);
            for (int index = 0; index < parameters.length; index++) {
                query.setString(index + 1, parameters[index]);
            }
            try (var result = query.executeQuery()) {
                assertTrue(result.next(), "Запрос должен вернуть один снимок");
                return JSON.readTree(result.getString(1));
            }
        }
    }

    void waitUntilReady() {
        await().alias("Gateway /health").atMost(Duration.ofSeconds(90)).ignoreExceptions()
                .until(() -> request(GATEWAY).get("/health").statusCode() == 200);
        waitForBinLookup();
    }

    void waitForBinLookup() {
        await().alias("Bin Lookup /actuator/health").atMost(Duration.ofSeconds(90)).ignoreExceptions()
                .until(() -> request(BIN_LOOKUP).get("/actuator/health").statusCode() == 200);
    }

    void waitForBinLookupToStop() {
        await().alias("Bin Lookup недоступен").atMost(Duration.ofSeconds(15)).until(() -> {
            try {
                return request(BIN_LOOKUP).get("/actuator/health").statusCode() != 200;
            } catch (Exception exception) {
                if (exception instanceof IOException) {
                    return true;
                }
                throw exception;
            }
        });
        Reporter.log("Bin Lookup /actuator/health недоступен", true);
    }

    void binLookup(String action) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("docker", "compose", action, "bin-lookup").inheritIO().start();
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Истекло время выполнения docker compose " + action + " bin-lookup");
        }
        assertEquals(process.exitValue(), 0, "docker compose " + action + " bin-lookup");
        Reporter.log("docker compose " + action + " bin-lookup", true);
    }

    static ConditionFactory async(String description) {
        return await().alias(description).atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofMillis(200));
    }

    private static Response post(String path, Map<String, Object> body) {
        return request(GATEWAY).contentType("application/json").body(body).post(path);
    }

    private static RequestSpecification request(String baseUri) {
        return given().baseUri(baseUri).config(HTTP);
    }

    private static Reply report(String label, Response response) throws IOException {
        String body = response.asString();
        Reporter.log(label + " response HTTP " + response.statusCode() + " " + body, true);
        return new Reply(response.statusCode(), JSON.readTree(body));
    }

    private static String setting(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback);
    }
}
