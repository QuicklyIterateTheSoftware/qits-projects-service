package eu.wohlben.qits.projects.targethost;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * qits-system's lease, work-volume and target doors, as the front desks use them (epic qits-1481,
 * qits-1551): a DESK lease per desk — {@code slotType DESK}, {@code ownerRef <projectId>}, {@code
 * workKey desk-<projectId>} — asked for, rolled, read, listed and ended, its work volume purged with
 * the desk, and the targets listed for a legacy desk's pin; a RUNNING lease whose container's
 * resolvers are stale is refreshed (qits-2091). {@link HttpSystemLeases} is the shipped
 * implementation; a suite stands in for it.
 *
 * <p>Nothing here is called inside a transaction: every method is an HTTP call.
 */
public interface SystemLeases {

  /** The slot type every lease of this service is. */
  String SLOT_TYPE = "DESK";

  /** The owner qits-system names this service's leases by. */
  String OWNER = "qits-projects";

  /** How long a desk's removal waits for its lease to finish ending before it purges the volume. */
  Duration ENDING_DEADLINE = Duration.ofSeconds(60);

  /** {@code desk-<projectId>}: the work key, and so the name of the desk's work volume on a target. */
  static String workKey(String projectId) {
    return "desk-" + projectId;
  }

  /** A lease's life, as qits-system spells it. {@link #UNKNOWN} for a word this build does not know. */
  enum LeaseState {
    QUEUED,
    GRANTED,
    RUNNING,
    EXITED,
    FAILED,
    ENDING,
    ENDED,
    UNKNOWN;

    public static LeaseState parse(String value) {
      if (value == null) {
        return UNKNOWN;
      }
      try {
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException unknown) {
        return UNKNOWN;
      }
    }

    /** Every state but ENDED holds the owner ref: qits-system refuses a second lease for it. */
    public boolean live() {
      return this != ENDED;
    }
  }

  /** {@code LeaseSpec.limits}; an unset limit is left out. */
  record Limits(String memory, String memorySwap, Long pidsLimit, String cpus, Integer oomScoreAdj) {}

  /** {@code LeaseSpec{image, env, user, limits}}. The environment carries the lease's token. */
  record LeaseSpec(String image, Map<String, String> env, String user, Limits limits) {
    @Override
    public String toString() {
      return "LeaseSpec[image=" + image + ", user=" + user + ", limits=" + limits + "]";
    }
  }

  /** A retired runner's container and volume a lease takes over (legacy adoption). */
  record Adopt(String container, String volume) {}

  /**
   * What a desk's start asks for.
   *
   * @param projectId the desk's project: its {@code ownerRef} and its work key. The lease's own
   *     {@code projectId} is not sent: the owner ref already names it, and qits-system's DESK
   *     tenant states record none
   * @param adopt the retired runner's container and volume, or null
   * @param pinTargetId the one target to consider, or null for any
   */
  record LeaseRequest(String projectId, LeaseSpec spec, Adopt adopt, UUID pinTargetId) {}

  /**
   * One lease as qits-system answers it, narrowed to what this service reads.
   *
   * @param ownerRef the project id it was asked for
   * @param slotType DESK for every lease of this service's
   * @param targetId null while QUEUED
   * @param exitCode set for EXITED
   * @param detail why a QUEUED lease waits, or why it failed or exited
   * @param specHash qits-system's hash of the spec the lease runs
   * @param resolversStale whether the runner last reported the node to have a DNS resolver the
   *     container lacks (qits-2091): the runner decides a container's resolvers only at create, and
   *     a {@link #refresh} cures it. Null where the source does not say it (an event, a qits-system
   *     before qits-2091)
   * @param generation the lease's refresh counter (qits-2091), raised by every {@link #refresh};
   *     null where the source does not say it
   */
  record Lease(
      UUID id,
      String ownerRef,
      String slotType,
      LeaseState state,
      UUID targetId,
      Integer exitCode,
      String detail,
      String specHash,
      Instant requestedAt,
      Boolean resolversStale,
      Long generation) {

    /** A lease as a source that says nothing of its resolvers reports it. */
    public Lease(
        UUID id,
        String ownerRef,
        String slotType,
        LeaseState state,
        UUID targetId,
        Integer exitCode,
        String detail,
        String specHash,
        Instant requestedAt) {
      this(id, ownerRef, slotType, state, targetId, exitCode, detail, specHash, requestedAt, null, null);
    }
  }

  /**
   * One target, as the listing shows it; {@code engineId} and {@code hostname} may be null.
   *
   * @param deskReservation {@code reservations.desk}: how many DESK slots this target reserves, 0
   *     when it reserves none. Read by {@code DeskLeases.legacyPin}'s sole-desk-reserving-target
   *     fallback (qits-1551).
   * @param connected whether a runner serves the target now (qits-3249)
   * @param connectedSince when the serving connection said {@code hello}; null while not connected
   * @param lastSeenAt when the target's runner was last heard from; null before it ever was
   * @param claudeLogin {@code login.claude}: {@code PRESENT}, {@code ABSENT} or {@code UNKNOWN}, or
   *     null when not reported
   * @param workspaceUsed {@code used.workspace}: its GRANTED, RUNNING and ENDING WORKSPACE leases
   * @param workspaceMaximum {@code maximums.workspace}; null when the type has no ceiling
   * @param slotsTotal the effective slots total placement grants against
   * @param connectionState {@code CONNECTED}, {@code UPGRADING} or {@code DISCONNECTED}
   *     (qits-3630); null from a qits-system that does not report it. {@code connected} stays
   *     "takes new leases", so it is false while the runner upgrades.
   * @param upgradingFrom the draining runner's version; null unless {@code UPGRADING}
   * @param upgradingTo the pinned version its successor starts at; null unless {@code UPGRADING}
   */
  record Target(
      UUID id,
      String name,
      String engineId,
      String hostname,
      int deskReservation,
      boolean connected,
      Instant connectedSince,
      Instant lastSeenAt,
      String claudeLogin,
      int workspaceUsed,
      Integer workspaceMaximum,
      int slotsTotal,
      String connectionState,
      String upgradingFrom,
      String upgradingTo) {

    public static final String CONNECTED = "CONNECTED";

    public static final String UPGRADING = "UPGRADING";

    public static final String DISCONNECTED = "DISCONNECTED";

    /** A target from a qits-system that does not report the connection state. */
    public Target(
        UUID id,
        String name,
        String engineId,
        String hostname,
        int deskReservation,
        boolean connected,
        Instant connectedSince,
        Instant lastSeenAt,
        String claudeLogin,
        int workspaceUsed,
        Integer workspaceMaximum,
        int slotsTotal) {
      this(
          id, name, engineId, hostname, deskReservation, connected, connectedSince, lastSeenAt,
          claudeLogin, workspaceUsed, workspaceMaximum, slotsTotal, null, null, null);
    }

    /** A target as a reader that needs only the desk pin's fields sees it. */
    public Target(UUID id, String name, String engineId, String hostname, int deskReservation) {
      this(id, name, engineId, hostname, deskReservation, false, null, null, null, 0, null, 0);
    }

    /**
     * {@code connectionState}, or, when qits-system does not report it (or reports a word not
     * known here), {@code CONNECTED} or {@code DISCONNECTED} read off {@code connected}.
     */
    public String state() {
      if (CONNECTED.equals(connectionState)
          || UPGRADING.equals(connectionState)
          || DISCONNECTED.equals(connectionState)) {
        return connectionState;
      }
      return connected ? CONNECTED : DISCONNECTED;
    }

    /** Whether a runner is there: connected, or upgrading (draining toward its successor). */
    public boolean reachable() {
      return !DISCONNECTED.equals(state());
    }
  }

  /**
   * qits-system refused or did not answer a lease call.
   *
   * @param status the HTTP status, or -1 when nothing answered
   * @param code the refusal's code ({@code IMAGE_NOT_ALLOWED}, {@code LEASE_EXISTS}, …), or null
   */
  final class LeaseRefused extends RuntimeException {
    private final int status;
    private final String code;

    public LeaseRefused(int status, String code, String message, Throwable cause) {
      super(message, cause);
      this.status = status;
      this.code = code;
    }

    public int status() {
      return status;
    }

    public String code() {
      return code;
    }

    /** A refusal about the request itself (4xx but 409): asking again will not change it. */
    public boolean permanent() {
      return status >= 400 && status < 500 && status != 409;
    }
  }

  /** {@code POST /system/api/leases}: the lease, QUEUED (or further, if it moved at once). */
  Lease create(LeaseRequest request);

  /** {@code GET /system/api/leases/{id}}; empty when there is no such lease (404). */
  Optional<Lease> get(UUID leaseId);

  /** {@code GET /system/api/leases}: this service's own leases. Throws when unreadable. */
  List<Lease> list();

  /** {@code PUT /system/api/leases/{id}/spec}: the lease with its new spec — a roll. */
  Lease replaceSpec(UUID leaseId, LeaseSpec spec);

  /**
   * {@code POST /system/api/leases/{id}/refresh} (qits-2091): the RUNNING lease with its {@code
   * generation} raised by one, on which its runner recreates the container on the same work volume —
   * so it takes the node's current DNS resolvers, and every process in it restarts.
   *
   * @throws LeaseRefused 409 {@code LEASE_NOT_RUNNING} for a lease that is not RUNNING
   */
  Lease refresh(UUID leaseId);

  /** {@code DELETE /system/api/leases/{id}}: ENDING or ENDED; empty when there is no such lease. */
  Optional<Lease> end(UUID leaseId);

  /**
   * {@code DELETE /system/api/work-volumes/{workKey}}: true when the volume is marked for purging,
   * false when there is none.
   *
   * @throws LeaseRefused 409 {@code WORK_VOLUME_IN_USE} while a lease that has not ENDED uses it
   */
  boolean purgeWorkVolume(String workKey);

  /** {@code GET /system/api/targets}. Throws when unreadable. */
  List<Target> targets();

  /** The slot type a delivery desk's agents run in (qits-2573). */
  String WORKSPACE = "WORKSPACE";

  /**
   * One target's part of a {@link Capacity}.
   *
   * @param held its GRANTED, RUNNING and ENDING leases of the type
   * @param grantable how many more of the type it would grant now
   * @param detail the allocator's refusal that stopped the count, e.g. {@code target ws-proof runs
   *     its maximum of 3 WORKSPACE lease(s)}; null when it says none
   */
  record TargetCapacity(String name, int held, int grantable, String detail) {}

  /**
   * How many more leases of one slot type the targets can grant now, by qits-system's allocator's
   * own rule over its slots, memory and queue (qits-2573).
   *
   * @param grantable the sum of the targets' {@code grantable}
   * @param held the type's GRANTED, RUNNING and ENDING leases on every target
   * @param queued the type's QUEUED leases
   */
  record Capacity(int grantable, int held, int queued, List<TargetCapacity> targets) {
    public Capacity {
      targets = targets == null ? List.of() : List.copyOf(targets);
    }
  }

  /**
   * {@code GET /system/api/targets/capacity?slotType=<slotType>} (qits-2573). <b>Never throws</b>:
   * a qits-system that cannot be asked, or answers unreadably, is a warning and {@link
   * Optional#empty()} — the capacity is unknown, never 0 and never a configured number.
   */
  Optional<Capacity> capacity(String slotType);
}
