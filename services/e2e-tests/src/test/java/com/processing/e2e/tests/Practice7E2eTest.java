package com.processing.e2e.tests;

import com.fasterxml.jackson.databind.JsonNode;
import com.processing.e2e.tests.Practice7Stack.Purchase;
import com.processing.e2e.tests.Practice7Stack.Reply;
import org.awaitility.core.ConditionTimeoutException;
import org.testng.Reporter;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.processing.e2e.tests.Practice7Stack.async;
import static org.testng.Assert.assertEquals;

@Test(singleThreaded = true)
public class Practice7E2eTest {
    private static final String RESERVE = "CardServiceReserveEvent";
    private static final String ROLLBACK = "CardServiceRollbackEvent";
    private final Practice7Stack stack = new Practice7Stack();

    @BeforeClass
    public void waitForStack() {
        stack.waitUntilReady();
    }

    @Test(description = "SC-001: покупка APPROVED")
    public void approvedPurchase() throws Exception {
        SoftAssert checks = new SoftAssert();
        String pan = stack.createCard(10_000, 50_000, 500_000);
        JsonNode before = stack.state("до покупки", pan);
        checkMoney(checks, before.path("balance"), 10_000, "Начальный баланс");
        Purchase purchase = stack.purchase(pan, 1_500, Instant.now());
        checkPurchase(checks, purchase, stack.authorize(purchase));
        checks.assertAll();
    }

    @Test(description = "SC-002: отказ 51 при недостатке средств")
    public void insufficientFunds() throws Exception {
        SoftAssert checks = new SoftAssert();
        String pan = stack.createCard(1_000, 50_000, 500_000);
        Purchase purchase = stack.purchase(pan, 1_500, Instant.now());
        JsonNode before = stack.state("до отказа 51", pan);
        checkDecline(checks, purchase, before, "51", "INSUFFICIENT_FUNDS");
        checkNotifications(checks, purchase, null, List.of());
        checks.assertAll();
    }

    @Test(description = "SC-003: отказ 61 при превышении дневного и месячного лимита")
    public void limitExceeded() throws Exception {
        SoftAssert checks = new SoftAssert();
        String pan = stack.createCard(10_000, 2_000, 2_500);
        // Два дня одного месяца, независимо от даты запуска и перехода через полночь.
        Instant firstDay = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        Purchase seed = stack.purchase(pan, 1_500, firstDay);
        Reply approved = stack.authorize(seed);
        JsonNode before = checkPurchase(checks, seed, approved);

        Purchase daily = stack.purchase(pan, 600, firstDay);
        checkDecline(checks, daily, before, "61", "EXCEEDS_AMOUNT_LIMIT");
        Purchase monthly = stack.purchase(pan, 1_100, firstDay.plus(Duration.ofDays(1)));
        checkDecline(checks, monthly, before, "61", "EXCEEDS_AMOUNT_LIMIT");
        checkNotifications(checks, seed, approved.body().path("rrn").asText(), List.of(RESERVE));
        checks.assertAll();
    }

    @Test(description = "SC-004: возврат и повтор с тем же RRN")
    public void rollbackOnlyOnce() throws Exception {
        SoftAssert checks = new SoftAssert();
        String pan = stack.createCard(10_000, 50_000, 500_000);
        Purchase purchase = stack.purchase(pan, 1_500, Instant.now());
        Reply approved = stack.authorize(purchase);
        JsonNode reserved = checkPurchase(checks, purchase, approved);
        String rrn = approved.body().path("rrn").asText();
        if (!rrn.matches("[0-9]{12}")) {
            checks.assertAll();
        }

        Reply rollback = stack.rollback(purchase, rrn);
        checks.assertEquals(rollback.status(), 200, "HTTP первого возврата");
        checkMoney(checks, rollback.body().path("availableBalance"), 10_000, "Баланс в ответе возврата");
        JsonNode restored = stack.state("после возврата", pan);
        checkMoney(checks, restored.path("balance"), 10_000, "Баланс после возврата");
        checkReservation(checks, restored, purchase, rrn, "ROLLED_BACK");
        checks.assertEquals(restored.path("limits"), reserved.path("limits"), "Счётчики после возврата через Cards");
        JsonNode rollbacks = restored.path("rollbacks");
        checks.assertEquals(rollbacks.size(), 1, "Число записей о возврате");
        checks.assertEquals(rollbacks.path(0).path("rrn").asText(), rrn, "RRN в записи возврата");
        checkMoney(checks, rollbacks.path(0).path("amount"), purchase.amount(), "Сумма в записи возврата");

        Reply retry = stack.rollback(purchase, rrn);
        checks.assertEquals(retry.status(), 409, "Повтор полного возврата возвращает конфликт");
        checks.assertEquals(stack.state("после повтора возврата", pan), restored, "Повтор не меняет состояние БД");
        checkLogger(checks, purchase, approved, "APPROVED", null);
        checkNotifications(checks, purchase, rrn, List.of(RESERVE, ROLLBACK));
        checks.assertAll();
    }

    @Test(description = "SC-005: авторизация при остановленном Bin Lookup")
    public void binLookupUnavailable() throws Exception {
        SoftAssert checks = new SoftAssert();
        String pan = stack.createCard(10_000, 50_000, 500_000);
        Purchase purchase = stack.purchase(pan, 1_500, Instant.now());
        try {
            stack.binLookup("stop");
            stack.waitForBinLookupToStop();
            Reply approved = stack.authorize(purchase);
            checkPurchase(checks, purchase, approved);
            checks.assertAll();
        } finally {
            stack.binLookup("start");
            stack.waitForBinLookup();
        }
    }

    private JsonNode checkPurchase(SoftAssert checks, Purchase purchase, Reply reply) throws Exception {
        JsonNode body = reply.body();
        String rrn = body.path("rrn").asText();
        checks.assertEquals(reply.status(), 200, "HTTP авторизации");
        checks.assertEquals(body.path("stan").asText(), purchase.stan(), "STAN в ответе");
        checks.assertEquals(body.path("status").asText(), "APPROVED", "Статус покупки");
        checks.assertEquals(body.path("responseCode").asText(), "00", "Код покупки");
        checks.assertTrue(rrn.matches("[0-9]{12}"), "RRN должен содержать 12 цифр");
        checks.assertTrue(body.path("authCode").asText().matches("[A-Z0-9]{6}"), "Формат кода авторизации");

        JsonNode state = stack.state("после покупки", purchase.pan());
        checkMoney(checks, state.path("balance"), 10_000 - purchase.amount(), "Баланс после покупки");
        JsonNode limits = state.path("limits");
        checks.assertEquals(limits.size(), 1, "Строки limit_usage после покупки");
        checkMoney(checks, limits.path(0).path("daily_amount"), purchase.amount(), "Дневной счётчик");
        checkMoney(checks, limits.path(0).path("monthly_amount"), purchase.amount(), "Месячный счётчик");
        checkReservation(checks, state, purchase, rrn, "RESERVED");
        checks.assertEquals(state.path("rollbacks").size(), 0, "Возвраты после покупки");
        checkLogger(checks, purchase, reply, "APPROVED", null);
        checkNotifications(checks, purchase, rrn, List.of(RESERVE));
        return state;
    }

    private void checkDecline(
            SoftAssert checks, Purchase purchase, JsonNode before, String code, String reason) throws Exception {
        Reply reply = stack.authorize(purchase);
        JsonNode body = reply.body();
        checks.assertEquals(reply.status(), 200, "HTTP отказа " + code);
        checks.assertEquals(body.path("stan").asText(), purchase.stan(), "STAN в отказе");
        checks.assertEquals(body.path("status").asText(), "DECLINED", "Статус отказа " + code);
        checks.assertEquals(body.path("responseCode").asText(), code, "Код отказа " + code);
        checks.assertEquals(body.path("declineReason").asText(), reason, "Причина отказа " + code);
        checks.assertTrue(body.path("rrn").isNull(), "RRN при отказе " + code);
        checks.assertTrue(body.path("authCode").isNull(), "Код авторизации при отказе " + code);
        checks.assertEquals(stack.state("после операции с ожидаемым кодом " + code, purchase.pan()), before,
                "Баланс, лимиты и резервы после отказа " + code);
        checkLogger(checks, purchase, reply, "DECLINED", reason);
    }

    private static void checkReservation(
            SoftAssert checks, JsonNode state, Purchase purchase, String rrn, String status) {
        JsonNode reservations = state.path("reservations");
        checks.assertEquals(reservations.size(), 1, "Число резервов");
        JsonNode reservation = reservations.path(0);
        checks.assertEquals(reservation.path("rrn").asText(), rrn, "RRN резерва");
        checks.assertEquals(reservation.path("status").asText(), status, "Статус резерва");
        checkMoney(checks, reservation.path("amount"), purchase.amount(), "Сумма резерва");
    }

    private void checkLogger(SoftAssert checks, Purchase purchase, Reply reply, String status, String reason) {
        AtomicReference<JsonNode> stored = new AtomicReference<>();
        AtomicReference<Reply> search = new AtomicReference<>();
        try {
            async("Transaction Logger STAN=" + purchase.stan()).untilAsserted(() -> {
                stored.set(stack.transactions(purchase));
                search.set(stack.search(purchase));
                assertEquals(stored.get().size(), 1, "Одна запись в таблице transactions");
                assertEquals(search.get().status(), 200, "HTTP поиска через Gateway");
                assertEquals(matching(search.get().body().path("transactions"), purchase).size(), 1,
                        "Одна запись для STAN и terminalId в результатах поиска");
            });
        } catch (ConditionTimeoutException exception) {
            checks.fail(exception.getMessage());
        } finally {
            Reporter.log("PostgreSQL transactions STAN=" + purchase.stan() + " " + stored.get(), true);
            Reporter.log("GET /api/transactions/search PAN=" + purchase.pan() + " " + search.get(), true);
        }
        if (stored.get() != null && stored.get().size() == 1) {
            JsonNode transaction = stored.get().path(0);
            checks.assertEquals(transaction.path("status").asText(), status, "Статус в Logger");
            checks.assertEquals(transaction.path("declineReason").asText(null), reason, "Причина в Logger");
            checks.assertEquals(transaction.path("rrn"), reply.body().path("rrn"), "RRN в Logger");
            checks.assertEquals(transaction.path("authCode"), reply.body().path("authCode"), "AuthCode в Logger");
            checks.assertEquals(transaction.path("issuerId").asText(), "ISS001", "Эмитент в Logger");
            checkMoney(checks, transaction.path("amount"), purchase.amount(), "Сумма в Logger");
        }
    }

    private static List<JsonNode> matching(JsonNode transactions, Purchase purchase) {
        List<JsonNode> matches = new ArrayList<>();
        for (JsonNode transaction : transactions) {
            if (purchase.stan().equals(transaction.path("stan").asText())
                    && purchase.terminalId().equals(transaction.path("terminalId").asText())) {
                matches.add(transaction);
            }
        }
        return matches;
    }

    private void checkNotifications(SoftAssert checks, Purchase purchase, String rrn, List<String> types) {
        AtomicReference<JsonNode> observed = new AtomicReference<>();
        try {
            async("Notification Service PAN=" + purchase.pan()).during(Duration.ofSeconds(1)).untilAsserted(() -> {
                JsonNode notifications = stack.notifications(purchase.pan());
                observed.set(notifications);
                List<String> actualTypes = new ArrayList<>();
                for (JsonNode event : notifications) {
                    if (RESERVE.equals(event.path("type").asText()) || ROLLBACK.equals(event.path("type").asText())) {
                        actualTypes.add(event.path("type").asText());
                        assertEquals(event.path("payload").path("rrn").asText(), rrn, "RRN уведомления");
                        assertEquals(event.path("payload").path("amount").asInt(), purchase.amount(),
                                "Сумма уведомления");
                    }
                }
                actualTypes.sort(String::compareTo);
                assertEquals(actualTypes, types.stream().sorted().toList(), "Уведомления резерва и возврата");
            });
        } catch (ConditionTimeoutException exception) {
            checks.fail(exception.getMessage());
        } finally {
            Reporter.log("PostgreSQL card_notifications PAN=" + purchase.pan() + " " + observed.get(), true);
        }
    }

    private static void checkMoney(SoftAssert checks, JsonNode actual, int expected, String description) {
        checks.assertTrue(actual.isNumber() && actual.decimalValue().compareTo(BigDecimal.valueOf(expected)) == 0,
                description + " должен быть " + expected + ", получено " + actual);
    }
}
