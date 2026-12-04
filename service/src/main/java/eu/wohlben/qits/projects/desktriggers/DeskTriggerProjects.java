package eu.wohlben.qits.projects.desktriggers;

import eu.wohlben.qits.projects.entity.Project;

/**
 * <b>The project an event names</b> (qits-3077, epic qits-2909 phase B): an event's {@code
 * projectId} is the project's UUID today and its slug ({@code qits}) once the publishers move, and
 * events already on the bus keep the UUID for good. Every desk trigger source and the listener
 * resolve through here, so both forms find the one project, and the window and every dedupe key are
 * built from its UUID ({@code project.id}), never from the form the event happened to carry.
 *
 * <p>Runs in the caller's {@code projects} transaction.
 */
final class DeskTriggerProjects {

  private DeskTriggerProjects() {}

  /** The project {@code idOrSlug} names, by id, else by slug; null when blank or unknown. */
  static Project resolve(String idOrSlug) {
    if (idOrSlug == null || idOrSlug.isBlank()) {
      return null;
    }
    Project byId = Project.findById(idOrSlug);
    if (byId != null) {
      return byId;
    }
    return Project.<Project>find("slug", idOrSlug).firstResult();
  }
}
