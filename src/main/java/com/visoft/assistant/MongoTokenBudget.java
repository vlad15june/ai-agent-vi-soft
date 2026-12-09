package com.visoft.assistant;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.function.ToLongFunction;
import java.util.logging.Logger;

/**
 * {@link TokenBudget} on MongoDB: one document per user per calendar month (UTC).
 *
 * <pre>
 * token_budgets: {
 *   _id: "user-42:2026-12", userId: "user-42", period: "2026-12",
 *   limit: 200000, used: 15300, reserved: 21000,
 *   reservations: [ { id: "…", credits: 21000, at: ISODate(…) } ]
 * }
 * </pre>
 *
 * Every change is a single-document update, so it is atomic without transactions: a reservation succeeds
 * only if {@code used + reserved + credits <= limit} at the moment of the write, even with parallel requests.
 * Open reservations are kept in the document so that a crashed process cannot leak them:
 * run {@link #releaseStale(Duration)} on a schedule.
 */
public final class MongoTokenBudget implements TokenBudget {
    private static final Logger LOG = Logger.getLogger(MongoTokenBudget.class.getName());

    private final MongoCollection<Document> budgets;
    private final ToLongFunction<String> limitForUser;
    private final Clock clock;

    /**
     * @param limitForUser monthly credit limit for a user, e.g. from their plan. Read when the user's
     *                     budget for a new month is created; to change it within a month use {@link #setLimit}.
     */
    public MongoTokenBudget(MongoDatabase db, ToLongFunction<String> limitForUser, Clock clock) {
        this.budgets = db.getCollection("token_budgets");
        this.limitForUser = limitForUser;
        this.clock = clock;
        budgets.createIndex(Indexes.ascending("reservations.at"));
    }

    public MongoTokenBudget(MongoDatabase db, ToLongFunction<String> limitForUser) {
        this(db, limitForUser, Clock.systemUTC());
    }

    @Override
    public long remaining(String userId) {
        Document doc = budgets.find(Filters.eq("_id", budgetId(userId))).first();
        if (doc == null) {
            return limitForUser.applyAsLong(userId);
        }
        return Math.max(0, num(doc, "limit") - num(doc, "used") - num(doc, "reserved"));
    }

    @Override
    public Reservation reserve(String userId, long credits) {
        if (credits <= 0) throw new IllegalArgumentException("credits must be positive");
        String budgetId = ensureBudget(userId);
        Reservation reservation = new Reservation(budgetId, UUID.randomUUID().toString(), credits);

        // used + reserved + credits <= limit, checked and applied in one atomic update
        Bson fits = Filters.expr(new Document("$lte", List.of(
            new Document("$add", List.of("$used", "$reserved", credits)),
            "$limit")));
        UpdateResult result = budgets.updateOne(
            Filters.and(Filters.eq("_id", budgetId), fits),
            Updates.combine(
                Updates.inc("reserved", credits),
                Updates.push("reservations", new Document("id", reservation.id())
                    .append("credits", credits)
                    .append("at", Date.from(clock.instant())))));

        if (result.getModifiedCount() == 0) {
            throw new BudgetExceededException("Token limit for this period is used up");
        }
        return reservation;
    }

    @Override
    public void settle(Reservation r, long actualCredits) {
        long charge = Math.max(0, actualCredits);
        UpdateResult result = budgets.updateOne(
            Filters.and(Filters.eq("_id", r.budgetId()), Filters.eq("reservations.id", r.id())),
            Updates.combine(
                Updates.inc("used", charge),
                Updates.inc("reserved", -r.credits()),
                Updates.pull("reservations", new Document("id", r.id()))));

        if (result.getMatchedCount() == 0) {
            // The reservation is gone (released as stale). The model call did happen, so still charge it.
            LOG.warning("Settling a reservation that no longer exists: " + r.id() + "; charging usage only");
            budgets.updateOne(Filters.eq("_id", r.budgetId()), Updates.inc("used", charge));
        }
    }

    @Override
    public void release(Reservation r) {
        budgets.updateOne(
            Filters.and(Filters.eq("_id", r.budgetId()), Filters.eq("reservations.id", r.id())),
            Updates.combine(
                Updates.inc("reserved", -r.credits()),
                Updates.pull("reservations", new Document("id", r.id()))));
    }

    /** Sets the user's limit for the current month, e.g. after a plan upgrade. */
    public void setLimit(String userId, long limit) {
        String budgetId = ensureBudget(userId);
        budgets.updateOne(Filters.eq("_id", budgetId), Updates.set("limit", limit));
    }

    /**
     * Frees reservations older than {@code olderThan}: left behind by a process that crashed between
     * reserve and settle. Use a margin well above the longest possible model call including SDK retries
     * (e.g. 1 hour). Returns the number of reservations freed.
     */
    public int releaseStale(Duration olderThan) {
        Date cutoff = Date.from(clock.instant().minus(olderThan));
        int freed = 0;
        for (Document doc : budgets.find(Filters.lt("reservations.at", cutoff))) {
            List<Document> open = doc.getList("reservations", Document.class, List.of());
            for (Document res : new ArrayList<>(open)) {
                if (res.getDate("at").before(cutoff)) {
                    release(new Reservation(doc.getString("_id"), res.getString("id"), num(res, "credits")));
                    freed++;
                }
            }
        }
        return freed;
    }

    /** Creates this month's budget document if it does not exist yet; returns its id. */
    private String ensureBudget(String userId) {
        String budgetId = budgetId(userId);
        try {
            budgets.updateOne(
                Filters.eq("_id", budgetId),
                Updates.combine(
                    Updates.setOnInsert("userId", userId),
                    Updates.setOnInsert("period", period().toString()),
                    Updates.setOnInsert("limit", limitForUser.applyAsLong(userId)),
                    Updates.setOnInsert("used", 0L),
                    Updates.setOnInsert("reserved", 0L),
                    Updates.setOnInsert("reservations", List.of())),
                new UpdateOptions().upsert(true));
        } catch (MongoWriteException e) {
            // Two parallel first requests: the other one created the document. Anything else is a real error.
            if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) throw e;
        }
        return budgetId;
    }

    private String budgetId(String userId) {
        return userId + ":" + period();
    }

    private YearMonth period() {
        Instant now = clock.instant();
        return YearMonth.from(now.atZone(ZoneOffset.UTC));
    }

    private static long num(Document doc, String field) {
        Object v = doc.get(field);
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
