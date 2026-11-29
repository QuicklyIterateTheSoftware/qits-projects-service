-- A DESK TRIGGER IS DELIVERED ONLY WHEN THE DESK'S TRANSCRIPT SHOWS THE TURN (qits-2839).
--
-- The daemon's "delivered" means only that the keystrokes were written. On 2026-11-29 eight windows
-- read DELIVERED while the desk sat idle for hours with the text unsubmitted in its input line. A
-- window the daemon typed is now SENT, and becomes DELIVERED once the daemon's
-- POST front-desk/turn finds a user turn carrying "desk trigger <window id>" in the transcript.
--
--   sent_at            when the daemon typed it: the prompt's answer, or the pass that saw a
--                      queued one leave the daemon's queue; null before
--   nudged_at          when the sweep sent its one lone Enter (POST front-desk/submit) because
--                      the turn was not taken within qits.projects.desk-triggers.confirm-within
--   confirmed_at       the transcript's timestamp of the turn that carried the marker
--   issue              the qualified id of the ISSUE filed when the turn was still not taken
--                      after the nudge (state UNDELIVERED)
--   issue_resolved_at  when that issue was resolved: a later turn landed, the desk's session
--                      was replaced, or somebody closed it
--
-- desk_trigger_window.state is plain text with no check constraint (V57), so SENT and UNDELIVERED
-- need nothing here. Every column is nullable and none is backfilled: a window stored before was
-- never confirmed, and says so with a null confirmed_at.
alter table desk_trigger_window add column sent_at timestamp with time zone;
alter table desk_trigger_window add column nudged_at timestamp with time zone;
alter table desk_trigger_window add column confirmed_at timestamp with time zone;
alter table desk_trigger_window add column issue text;
alter table desk_trigger_window add column issue_resolved_at timestamp with time zone;
