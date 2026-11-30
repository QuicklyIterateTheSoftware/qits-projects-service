package eu.wohlben.qits.projects.entity;

import eu.wohlben.qits.eventstream.Uncaused;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * <b>One collection window of a project's desk triggers</b> (epic qits-1604, V57): what happened to
 * the project between {@link #openedAt} and {@link #closesAt}, sent to its delivery desk as one
 * prompt.
 *
 * <ul>
 *   <li><b>Opening</b> — the first trigger admitted for a project with no {@link
 *       DeskTriggerWindowState#OPEN OPEN} window opens one, closing a fixed window later; every later
 *       trigger joins it. {@link #closesAt} is never moved: a busy project is prompted on a clock,
 *       not when it goes quiet. At most one OPEN row per project (a partial unique index).
 *   <li><b>Closing</b> — the sweep renders {@link #message} from the window's {@link
 *       DeskTriggerEvent}s once {@link #closesAt} has passed, stamps {@link #closedAt} and makes it
 *       {@link DeskTriggerWindowState#OWED OWED}. Only the lines that still hold are rendered
 *       (qits-2501): a line the sweep found resolved or superseded is dropped ({@code
 *       DeskTriggerEvent#droppedAt}), and a window with no live line left closes {@link
 *       DeskTriggerWindowState#REDUNDANT REDUNDANT} without a prompt.
 *   <li><b>Delivering</b> — each attempt re-checks the lines and re-renders {@link #message} from
 *       those still live, with a fresh Slots reading, before it is sent; each counts in {@link
 *       #attempts} and leaves {@link #lastStatus}/{@link #lastDetail}; an accepted one stamps {@link
 *       #acceptedAt} and {@link #commandId} (and {@link #queuePosition} when it was queued).
 *   <li><b>Confirming</b> (qits-2839) — typed is not taken: an accepted window is {@link
 *       DeskTriggerWindowState#SENT SENT} (or {@link DeskTriggerWindowState#QUEUED QUEUED} until the
 *       daemon types it) and becomes {@link DeskTriggerWindowState#DELIVERED DELIVERED} with {@link
 *       #confirmedAt} only once the desk's transcript shows a user turn carrying its marker. Not
 *       taken in time, it is given one lone Enter ({@link #nudgedAt}); still not taken, it is {@link
 *       DeskTriggerWindowState#UNDELIVERED UNDELIVERED} and an {@link #issue} is filed.
 * </ul>
 *
 * <p>{@link Uncaused}: written by a bus consumer and a sweep, where no causation scope stands —
 * {@code ReleaseRequestApprovalNotice}'s reasoning.
 */
@Entity
@Table(name = "desk_trigger_window")
@Uncaused
public class DeskTriggerWindow extends PanacheEntityBase {

  @Id public UUID id;

  @Column(name = "project_id", nullable = false)
  public String projectId;

  @Column(name = "opened_at", nullable = false)
  public Instant openedAt;

  @Column(name = "closes_at", nullable = false)
  public Instant closesAt;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  public DeskTriggerWindowState state;

  /**
   * The exact text last sent (or about to be sent) to the desk; null while the window is OPEN, and
   * for a window that went REDUNDANT at its close.
   */
  @Column public String message;

  @Column(name = "closed_at")
  public Instant closedAt;

  @Column(nullable = false)
  public int attempts;

  @Column(name = "last_attempt_at")
  public Instant lastAttemptAt;

  /** The HTTP status of the last attempt, as the front desk's prompt door would have answered it. */
  @Column(name = "last_status")
  public Integer lastStatus;

  /** The daemon's reason for the last refusal, or why it could not be reached. */
  @Column(name = "last_detail")
  public String lastDetail;

  @Column(name = "accepted_at")
  public Instant acceptedAt;

  /** The kept desk command the message was given to, from the daemon's answer. */
  @Column(name = "command_id")
  public String commandId;

  /** Its place in the desk's prompt queue, when it was queued. */
  @Column(name = "queue_position")
  public Integer queuePosition;

  /** When the daemon typed it (qits-2839): the bound on confirming the turn runs from here. */
  @Column(name = "sent_at")
  public Instant sentAt;

  /**
   * When the daemon first answered the window still in its queue (V84): a QUEUED window that leaves
   * the queue after that was typed by the daemon; one never seen there is typed again.
   */
  @Column(name = "queue_seen_at")
  public Instant queueSeenAt;

  /** When the sweep sent its one lone Enter because the turn was not taken in time. */
  @Column(name = "nudged_at")
  public Instant nudgedAt;

  /** The transcript's timestamp of the user turn carrying this window's marker. */
  @Column(name = "confirmed_at")
  public Instant confirmedAt;

  /** The qualified id of the issue filed when it went UNDELIVERED. */
  @Column public String issue;

  /** When that issue was resolved. */
  @Column(name = "issue_resolved_at")
  public Instant issueResolvedAt;
}
