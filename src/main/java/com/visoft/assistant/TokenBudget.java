package com.visoft.assistant;

/**
 * Per-user token budget for one billing period.
 * Amounts are "credits": input + 5 x output + 0.1 x cache reads + 1.25 x cache writes.
 *
 * <p>Usage per model call: {@code reserve} the worst case before the call, then exactly one of
 * {@code settle} (with the actual usage) or {@code release} (the call failed with no usage).
 */
public interface TokenBudget {
    /** Credits still available in the current period (limit - used - reserved), never negative. */
    long remaining(String userId);

    /** Atomically reserves credits, or throws {@link BudgetExceededException} if they would exceed the limit. */
    Reservation reserve(String userId, long credits);

    /** Charges the actual usage and frees the reservation. Call once per reservation. */
    void settle(Reservation reservation, long actualCredits);

    /** Frees the whole reservation without charging anything. */
    void release(Reservation reservation);

    /** Handle returned by {@link #reserve}; {@code budgetId} identifies the user's budget for the period. */
    record Reservation(String budgetId, String id, long credits) {}

    class BudgetExceededException extends RuntimeException {
        public BudgetExceededException(String message) { super(message); }
    }
}
