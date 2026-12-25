package dev.example.sync;

/**
 * Builds the one-line text shown by a plugin's {@code status} command. Free of
 * Bukkit types so it can be unit tested.
 */
public final class SyncStatus {

    private SyncStatus() {
    }

    /**
     * @param backend         store type name, or {@code null} when not connected
     * @param lastSuccessMillis epoch millis of the last successful cycle, or
     *                        {@code 0} if none has succeeded
     * @param nowMillis       current epoch millis
     * @param intervalSeconds configured sync interval
     * @param lastError       description of the last failure, or {@code null}
     *                        when the last database round trip succeeded
     */
    public static String format(
            String backend,
            long lastSuccessMillis,
            long nowMillis,
            int intervalSeconds,
            String lastError
    ) {
        String age = lastSuccessMillis == 0L
                ? "never"
                : Math.max(0L, (nowMillis - lastSuccessMillis) / 1000L)
                + "s ago";

        return "backend="
                + (backend == null ? "none" : backend)
                + ", last-success="
                + age
                + ", interval="
                + intervalSeconds
                + "s, "
                + (lastError == null
                        ? "database=ok"
                        : "database/error=" + lastError);
    }

    /**
     * Describes a failure for {@code lastError}. Never returns {@code null}:
     * a {@code null} value means "healthy" to {@link #format}, so an exception
     * without a message must still be reported as an error.
     */
    public static String describe(Throwable throwable) {
        String message = throwable.getMessage();

        return message == null || message.isBlank()
                ? throwable.getClass().getSimpleName()
                : message;
    }
}
