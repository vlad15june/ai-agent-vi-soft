package com.visoft.assistant;

/**
 * Per-user token budget. Implement with an atomic UPDATE (Postgres) or a Lua script (Redis):
 *   UPDATE user_budget SET reserved = reserved + :r
 *   WHERE user_id = :u AND used + reserved + :r <= "limit";
 * Amounts are "credits": input + 5 x output + 0.1 x cache reads + 1.25 x cache writes.
 */
public interface TokenBudget {
    /** Credits still available (limit - used - reserved). */
    long remaining(String userId);

    /** Atomically reserves credits; returns a reservation id, or throws BudgetExceededException. */
    String reserve(String userId, long credits);

    /** Charges the actual usage and releases the rest of the reservation. */
    void settle(String reservationId, long actualCredits);

    /** Releases the whole reservation (call failed before any usage was reported). */
    void release(String reservationId);

    class BudgetExceededException extends RuntimeException {
        public BudgetExceededException(String message) { super(message); }
    }
}
