package eu.wohlben.qits.projects.desktriggers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * <b>A stuck state reaches the desk again until it moves</b> (qits-3096). The desk has no timer of
 * its own (qits-1597), so a source whose condition still holds after the desk was told raises it
 * again, on one cadence for every source: {@code qits.projects.desk-triggers.reraise.every}
 * ({@link #EVERY}, PT2H).
 *
 * <p>A line's <b>raise ordinal</b> is {@code n = floor((now - firstDue) / every)}, {@code firstDue}
 * being when the source's first line was due (its threshold, or the approval notice plus an hour).
 * Raise 0 keeps the source's own event id, so a line admitted before this rule stays the same line;
 * raise {@code n > 0} is {@code nameUUID(<base> | raise | n)} ({@link #key}). Each raise is a
 * distinct event id, so V65's {@code desk_trigger_event_once} index needs no change, and a source's
 * count guard on the current ordinal's key keeps each raise to one line however often it is
 * scanned. A pass that misses an ordinal (a restart) raises the current one and never catches up.
 *
 * <p>What raises nothing is the source's own business, and every source keeps it: the condition
 * must still hold as its {@code holds}/{@code resolved} decide, and nothing is raised past the
 * source's existing max age.
 */
final class DeskTriggerRaises {

  /** The setting every source reads its cadence from. */
  static final String EVERY = "qits.projects.desk-triggers.reraise.every";

  /** Its default, and the cadence of a source built outside CDI. */
  static final Duration DEFAULT_EVERY = Duration.ofHours(2);

  private DeskTriggerRaises() {}

  /**
   * The raise ordinal of a line first due at {@code firstDue}, at {@code now}; -1 before it is due.
   * A null, zero or negative {@code every} counts as {@link #DEFAULT_EVERY}.
   */
  static long ordinal(Instant firstDue, Instant now, Duration every) {
    if (firstDue == null || now.isBefore(firstDue)) {
      return -1;
    }
    return Duration.between(firstDue, now).toMillis() / step(every).toMillis();
  }

  /** The event id of raise {@code n} of the line keyed {@code base}: {@code base} itself for 0. */
  static UUID key(UUID base, long n) {
    if (n <= 0) {
      return base;
    }
    return UUID.nameUUIDFromBytes((base + "|raise|" + n).getBytes(StandardCharsets.UTF_8));
  }

  /**
   * The event ids of raises 0 to {@code upTo} of {@code base}, in order: what a source's
   * re-check accepts as the same condition. Raise 0 alone for an ordinal below 1.
   */
  static Set<UUID> keys(UUID base, long upTo) {
    Set<UUID> keys = new LinkedHashSet<>();
    for (long n = 0; n <= Math.max(0, upTo); n++) {
      keys.add(key(base, n));
    }
    return keys;
  }

  /** The cadence, {@link #DEFAULT_EVERY} for a missing or meaningless one. */
  static Duration step(Duration every) {
    return every == null || every.isZero() || every.isNegative() ? DEFAULT_EVERY : every;
  }
}
