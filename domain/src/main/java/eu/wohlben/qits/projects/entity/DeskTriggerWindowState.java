package eu.wohlben.qits.projects.entity;

/**
 * Where a {@link DeskTriggerWindow} stands (epic qits-1604). Stored as its name; grows without a
 * migration.
 */
public enum DeskTriggerWindowState {
  /** Admitting: every trigger of the project joins it until {@code closes_at}. At most one. */
  OPEN,
  /** Closed and rendered, not yet taken by the desk: the sweep tries it again. */
  OWED,
  /**
   * The desk's daemon typed it into the desk session (qits-2839), and the transcript has not shown
   * the turn yet. Confirmed within {@code qits.projects.desk-triggers.confirm-within} it is
   * DELIVERED; else it gets one lone Enter, and after another bound it is UNDELIVERED. While a
   * project has a SENT window no other window is typed.
   */
  SENT,
  /**
   * The desk's transcript shows a user turn carrying the window's marker ({@code confirmed_at}).
   * Before qits-2839, and for a daemon too old to be asked, it meant only that the daemon typed it.
   */
  DELIVERED,
  /**
   * The desk's daemon took it behind a running turn and has not typed it yet. Since qits-2839 not
   * final: once the daemon types it, it is SENT, or DELIVERED if the turn is already in the
   * transcript.
   */
  QUEUED,
  /**
   * Typed, given one lone Enter, and still not in the transcript (qits-2839): the desk never took
   * it. An issue is filed ({@code issue}); until it is resolved — a later turn lands, the desk's
   * session is replaced, or somebody closes it. It does not hold the next window back: the daemon types
   * that one only onto an idle desk with no draft, and its turn landing resolves the issue. Final
   * for the window unless its marker turns up after all, which makes it DELIVERED late.
   */
  UNDELIVERED,
  /** Never to be delivered: the daemon called the message malformed, or it was owed too long. */
  FAILED,
  /**
   * Closed without a prompt (qits-2501): at the close, or before a delivery attempt, none of its
   * lines still held — each was resolved or superseded (see {@code DeskTriggerEvent#droppedAt}) —
   * so there was nothing left to tell the desk. Its Slots reading alone is never sent. {@code
   * closed_at} is when it closed; {@code message} is null when it went REDUNDANT at the close, and
   * keeps the text last rendered when it went REDUNDANT before a delivery attempt. Final, like
   * DELIVERED: the next trigger opens a new OPEN window.
   */
  REDUNDANT
}
