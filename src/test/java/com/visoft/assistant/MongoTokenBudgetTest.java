package com.visoft.assistant;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Needs a MongoDB: set MONGO_URI (e.g. mongodb://127.0.0.1:27017). Skipped otherwise. */
class MongoTokenBudgetTest {
    private static MongoClient client;
    private static MongoDatabase db;
    private MongoTokenBudget budget;
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-10T10:00:00Z"));

    @BeforeAll
    static void connect() {
        String uri = System.getenv("MONGO_URI");
        assumeTrue(uri != null && !uri.isBlank(), "MONGO_URI not set");
        client = MongoClients.create(uri);
        db = client.getDatabase("qc_assistant_test");
    }

    @AfterAll
    static void disconnect() {
        if (client != null) { db.drop(); client.close(); }
    }

    @BeforeEach
    void clean() {
        db.getCollection("token_budgets").drop();
        budget = new MongoTokenBudget(db, userId -> 1_000, clock);
    }

    @Test
    void newUserHasFullLimit() {
        assertEquals(1_000, budget.remaining("u1"));
    }

    @Test
    void reserveAndSettleChargesActualUsage() {
        TokenBudget.Reservation r = budget.reserve("u1", 600);
        assertEquals(400, budget.remaining("u1"));
        budget.settle(r, 250);
        assertEquals(750, budget.remaining("u1"));
        Document doc = db.getCollection("token_budgets").find().first();
        assertEquals(250L, doc.get("used", Number.class).longValue());
        assertEquals(0L, doc.get("reserved", Number.class).longValue());
        assertTrue(doc.getList("reservations", Document.class).isEmpty());
    }

    @Test
    void rejectsReservationOverLimit() {
        budget.reserve("u1", 900);
        assertThrows(TokenBudget.BudgetExceededException.class, () -> budget.reserve("u1", 200));
        assertEquals(100, budget.remaining("u1"));
    }

    @Test
    void releaseFreesEverything() {
        TokenBudget.Reservation r = budget.reserve("u1", 500);
        budget.release(r);
        assertEquals(1_000, budget.remaining("u1"));
    }

    @Test
    void parallelReservationsNeverExceedLimit() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(20);
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            tasks.add(() -> {
                try { budget.reserve("u1", 100); return true; }
                catch (TokenBudget.BudgetExceededException e) { return false; }
            });
        }
        long succeeded = 0;
        for (Future<Boolean> f : pool.invokeAll(tasks)) if (f.get()) succeeded++;
        pool.shutdown();
        assertEquals(10, succeeded);
        assertEquals(0, budget.remaining("u1"));
    }

    @Test
    void staleReservationIsReleasedAndLateSettleStillCharges() {
        TokenBudget.Reservation r = budget.reserve("u1", 700);
        clock.advance(Duration.ofHours(2));
        assertEquals(1, budget.releaseStale(Duration.ofHours(1)));
        assertEquals(1_000, budget.remaining("u1"));

        budget.settle(r, 300);   // the model call did happen: charge it, without touching `reserved` again
        assertEquals(700, budget.remaining("u1"));
    }

    @Test
    void newMonthStartsWithFreshBudget() {
        budget.settle(budget.reserve("u1", 800), 800);
        assertEquals(200, budget.remaining("u1"));
        clock.set(Instant.parse("2027-01-01T00:00:01Z"));
        assertEquals(1_000, budget.remaining("u1"));
    }

    @Test
    void setLimitAppliesToCurrentMonth() {
        budget.settle(budget.reserve("u1", 800), 800);
        budget.setLimit("u1", 5_000);
        assertEquals(4_200, budget.remaining("u1"));
    }

    static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant start) { this.now = start; }
        void advance(Duration d) { now = now.plus(d); }
        void set(Instant i) { now = i; }
        @Override public Instant instant() { return now; }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
    }
}
